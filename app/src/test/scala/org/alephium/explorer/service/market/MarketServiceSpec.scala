// Copyright (c) Alephium
// SPDX-License-Identifier: LGPL-3.0-only

package org.alephium.explorer.service.market

import java.math.BigInteger
import java.net.InetAddress

import scala.collection.immutable.{ArraySeq, ListMap}
import scala.concurrent._
import scala.concurrent.duration._
import scala.util._

import io.vertx.core.Vertx
import io.vertx.ext.web._
import org.apache.pekko.testkit.SocketUtil
import org.scalatest.concurrent.ScalaFutures
import sttp.tapir._
import sttp.tapir.CodecFormat.TextPlain
import sttp.tapir.generic.auto._
import sttp.tapir.server.vertx.VertxFutureServerInterpreter._

import org.alephium.api.{alphJsonBody => jsonBody}
import org.alephium.api.model.{ContractState, Val, ValBool, ValByteVec, ValU256}
import org.alephium.explorer.AlephiumFutureSpec
import org.alephium.explorer.ConfigDefaults.groupSetting
import org.alephium.explorer.GenCoreApi.{apiKeyGen, contractStateGen}
import org.alephium.explorer.api.BaseEndpoint
import org.alephium.explorer.config.ExplorerConfig
import org.alephium.explorer.config.ExplorerConfig.PricePool
import org.alephium.explorer.service.{BlockFlowClient, EmptyBlockFlowClient}
import org.alephium.explorer.service.market.MarketService.MobulaPriceRequest
import org.alephium.explorer.web.Server
import org.alephium.json.Json._
import org.alephium.protocol.Hash
import org.alephium.protocol.model.{Address, ContractId}
import org.alephium.util.{AVector, Hex, U256}

class MarketServiceSpec extends AlephiumFutureSpec {
  import MarketServiceSpec._

  "return error when not started" in new Fixture {
    eventually {
      marketService.getPrices(marketConfig.chartSymbolName.keys.toList, "btc").isLeft is true
      marketService.getExchangeRates().isLeft is true
      marketService.getPriceChart(alph, "usd").isLeft is true
    }
  }

  "don't throw error when stopped while requesting" in new Fixture {

    val promise = Promise[Any]()

    marketService.start().futureValue
    marketService.getTokenListRemote(0).onComplete(result => promise.complete(result))
    marketService.stop().futureValue

    Try(promise.future.futureValue).isSuccess is true
  }

  "get prices, exchange rates and charts" in new Fixture {

    marketService.start().futureValue

    eventually {
      val prices =
        marketService.getPrices(marketConfig.chartSymbolName.keys.toList, "usd").rightValue

      prices.length is marketConfig.chartSymbolName.length

      prices(marketConfig.chartSymbolName.keys.indexOf(alph)) is Some(alphPrice)
      prices(marketConfig.chartSymbolName.keys.indexOf(usdt)) is Some(usdtPrice)
      prices(marketConfig.chartSymbolName.keys.indexOf(wbtc)) is Some(wbtcPrice)
      // WETH liquidity is not enough
      prices(marketConfig.chartSymbolName.keys.indexOf(weth)) is None
    }

    eventually {
      marketConfig.currencies.foreach { currency =>
        val prices =
          marketService.getPrices(ArraySeq(alph, usdt), currency).rightValue

        val usdRate =
          marketService.getExchangeRates().rightValue.find(_.currency == "usd").get

        val exchangeRate =
          marketService.getExchangeRates().rightValue.find(_.currency == currency).get

        prices(0) is Some(alphPrice * exchangeRate.value / usdRate.value)
        prices(1) is Some(usdtPrice * exchangeRate.value / usdRate.value)
      }
    }

    eventually {
      val prices = marketService.getPrices(ArraySeq("ALPH", "EMPTY"), "chf").rightValue

      prices.length is 2
      prices(1) is None
    }

    eventually {
      val exchangeRates = marketService.getExchangeRates().rightValue
      exchangeRates.map(_.currency).toSet is marketConfig.currencies.toSet
    }

    eventually {
      val btcChart = marketService.getPriceChart(alph, "btc").rightValue

      marketConfig.currencies.foreach { currency =>
        val chart =
          marketService.getPriceChart(alph, currency).rightValue
        val exchangeRate =
          marketService.getExchangeRates().rightValue.find(_.currency == currency).get

        chart.timestamps.length is chart.prices.length
        chart.timestamps is btcChart.timestamps
        chart.prices is btcChart.prices.map { value => value * exchangeRate.value }
      }
    }
  }

  "wait for token-list refresh to validate tokens" in new Fixture {

    usdtPrice = 0.0 // make usdt invalid

    marketService.start().futureValue

    eventually {
      marketService.getPrices(ArraySeq("USDT"), "usd").rightValue is ArraySeq(None)
    }

    usdtPrice = 1.0 // make usdt valid again

    // Refreshing prices should not change the result
    // As the token-list is not refreshed yet
    marketService.mobulaPricesCache.expireAndReloadFuture().futureValue
    eventually {
      marketService.getPrices(ArraySeq("USDT"), "usd").rightValue is ArraySeq(None)
    }

    // Refreshing token-list should change the result on next price reload
    marketService.tokenListCache.expireAndReloadFuture().futureValue
    marketService.mobulaPricesCache.expireAndReloadFuture().futureValue

    eventually {
      marketService.getPrices(ArraySeq("USDT"), "usd").rightValue is ArraySeq(Some(1.0))
    }
  }

  "support multiple symbol with same token" in new Fixture {

    marketService.start().futureValue

    eventually {
      marketService.getPrices(ArraySeq("USDC"), "usd").rightValue is ArraySeq(Some(usdcPrice))
      marketService.getPrices(ArraySeq("USDCeth"), "usd").rightValue is ArraySeq(Some(usdcPrice))
    }
  }

  "price PowFi tokens from their pools only" in new Fixture {

    marketService.start().futureValue

    eventually {
      val prices =
        marketService
          .getPrices(ArraySeq(alph, usdt, "ONION", "AURA", "AYIN", "DAI"), "usd")
          .rightValue

      (prices(2).get - onionInAlph * prices(0).get).abs < 1e-12 is true
      (prices(3).get - auraInUsdt * prices(1).get).abs < 1e-12 is true
      prices(4) is None
      prices(5) is None
    }
  }

  "price EX from the Elexium ALPH/EX pool" in new Fixture {
    marketService.start().futureValue

    eventually {
      ArraySeq("usd", "eur").foreach { currency =>
        val prices = marketService.getPrices(ArraySeq(alph, "EX"), currency).rightValue
        (prices(1).get - prices(0).get * exInAlph).abs < 1e-12 is true
      }
    }
  }

  "omit EX when the Elexium CPMM config points to a stable pool" in new Fixture {
    override def elexiumPoolStable: Boolean = true

    marketService.start().futureValue

    eventually {
      val prices = marketService.getPrices(ArraySeq(alph, "EX", "ONION"), "usd").rightValue
      prices(0) is Some(alphPrice)
      // An ONION quote confirms the shared pool cache has loaded.
      prices(2).isDefined is true
      prices(1) is None
    }
  }

  "price USD-pegged symbols at 1 USD" in new Fixture {
    override def usdPeggedSymbols: ArraySeq[String] = ArraySeq(usdt)
    val previousUsdtPrice                           = usdtPrice
    usdtPrice = 2.0

    marketService.start().futureValue

    eventually {
      val prices = marketService.getPrices(ArraySeq(usdt, "AURA"), "usd").rightValue

      prices(0) is Some(1.0)
      (prices(1).get - auraInUsdt).abs < 1e-12 is true
    }

    usdtPrice = previousUsdtPrice
  }

  trait Fixture {
    def usdPeggedSymbols: ArraySeq[String] = ArraySeq.empty
    def elexiumPoolStable: Boolean         = false

    val localhost: InetAddress = InetAddress.getByName("127.0.0.1")
    val coingeckoPort          = SocketUtil.temporaryLocalPort(SocketUtil.Both)
    val mobulaPort             = SocketUtil.temporaryLocalPort(SocketUtil.Both)
    val tokenListPort          = SocketUtil.temporaryLocalPort(SocketUtil.Both)
    val apiKey                 = apiKeyGen.sample.get

    val alph = "ALPH"
    val usdt = "USDT"
    val weth = "WETH"
    val wbtc = "WBTC"

    val marketConfig = ExplorerConfig.Market(
      MarketServiceSpec.symbolNames.updated("EX", "elexium"),
      MarketServiceSpec.symbolNames,
      MarketServiceSpec.currencies,
      ArraySeq(alph),
      usdPeggedSymbols,
      powfiPools = MarketServiceSpec.powfiPools,
      elexiumPools = ListMap("EX" -> PricePool(exPool, PricePool.ElexiumCpmm)),
      liquidityMinimum = 100,
      s"http://${localhost.getHostAddress()}:$mobulaPort",
      s"http://${localhost.getHostAddress()}:$coingeckoPort",
      s"http://${localhost.getHostAddress()}:$tokenListPort",
      Some(apiKey),
      mobulaMaxTokensPerRequest = 50,
      marketChartDays = 366,
      mobulaPricesExpirationTime = FiniteDuration(1, "minutes"),
      coingeckoPricesExpirationTime = FiniteDuration(1, "minutes"),
      ratesExpirationTime = FiniteDuration(1, "minutes"),
      priceChartsExpirationTime = FiniteDuration(1, "minutes"),
      tokenListExpirationTime = FiniteDuration(1, "minutes")
    )

    val poolStates = powfiPoolStates.updated(exPool, elexiumPoolState(elexiumPoolStable))
    val blockFlowClient: BlockFlowClient = new EmptyBlockFlowClient {
      override def fetchContractState(address: Address.Contract): Future[ContractState] =
        poolStates.get(address.contractId) match {
          case Some(state) => Future.successful(state)
          case None        => Future.failed(new Exception(s"Contract not found: $address"))
        }
    }

    val coingecko: MarketServiceSpec.CoingeckoMock =
      new MarketServiceSpec.CoingeckoMock(localhost, coingeckoPort)
    val mobula: MarketServiceSpec.MobulaMock =
      new MarketServiceSpec.MobulaMock(localhost, mobulaPort)
    val tokenList: MarketServiceSpec.TokenListMock =
      new MarketServiceSpec.TokenListMock(localhost, tokenListPort)
    val marketService: MarketService.MarketServiceImpl =
      new MarketService.MarketServiceImpl(marketConfig, Some(apiKey), blockFlowClient)
  }
}

object MarketServiceSpec {

  implicit val jsonSchema: Schema[ujson.Value] = Schema.string
  implicit val jsoncodec: Codec[String, ujson.Value, TextPlain] =
    Codec.string.map(value => ujson.read(value))(_.toString)

  val alphPrice          = 1.223123123
  val alphMobulaPrice    = 1.123123123
  val usdcPrice          = 1.0012412
  val wbtcPrice          = 67214.51967683395
  val wbtcCoingeckoPrice = 66000.0
  var usdtPrice          = 1.0012412
  val onionMobulaPrice   = 0.0318
  val auraMobulaPrice    = 0.00069

  val onionInAlph = 0.000138157860823049
  val auraInUsdt  = 0.00101582605111369
  val exInAlph    = 0.06097526185912617

  private def contractId(hex: String): ContractId = ContractId.unsafe(Hash.unsafe(Hex.unsafe(hex)))
  private def byteVec(hex: String): Val           = ValByteVec(Hex.unsafe(hex))
  private def u256(value: String): Val            = ValU256(U256.unsafe(new BigInteger(value)))
  private val zero: Val                           = u256("0")

  val alphId  = "0000000000000000000000000000000000000000000000000000000000000000"
  val usdtId  = "556d9582463fe44fbd108aedc9f409f69086dc78d994b88ea6c9e65f8bf98e00"
  val onionId = "a7af44d2756d69dedf4ea4cf8e6415f1188b80e99f217d0b73e270b9c0408300"
  val auraId  = "4e0515f9d7daabd7cdae603e355a9ea015b5288380ef2206a10a531bc858d600"
  val daiId   = "3d0a1895108782acfa875c2829b0bf76cb586d95ffa4ea9855982667cc73b700"
  val exId    = "cad22f7c98f13fe249c25199c61190a9fb4341f8af9b1c17fcff4cd4b2c3d200"

  val onionPool = contractId("9d72c74da2b22241cdba83e98e0dd562748b7eaffb45814695a22c18d33ebc00")
  val auraPool  = contractId("e30ba9494ef1701f8fa5cb211aa120c42af979aa12102adc8269668246887f00")
  val emptyPool = contractId("22" * 32)
  val exPool    = contractId("bdfd20e132d12bde6c8fe352e0458470932bfdcad242492e8a5458b23e7f8900")

  val powfiPools: ListMap[String, PricePool] = ListMap(
    "ONION" -> PricePool(onionPool, PricePool.PowfiClmm),
    "AURA"  -> PricePool(auraPool, PricePool.PowfiCpmm),
    "AYIN"  -> PricePool(contractId("11" * 32), PricePool.PowfiClmm),
    "DAI"   -> PricePool(emptyPool, PricePool.PowfiCpmm)
  )

  def elexiumPoolState(stable: Boolean): ContractState =
    poolState(
      AVector(byteVec(""), byteVec(""), ValBool(stable), byteVec(alphId), byteVec(exId)),
      AVector(
        u256("404252252795665655208714"),
        u256("102413953689073688076016"),
        u256("1679598423466965269940663")
      )
    )

  val powfiPoolStates: Map[ContractId, ContractState] = Map(
    onionPool -> poolState(
      AVector.fill(6)(zero) ++ AVector(byteVec(alphId), byteVec(onionId)),
      AVector(zero, u256("6740494887821641355180417608032"))
    ),
    auraPool -> poolState(
      AVector(zero, byteVec(auraId), byteVec(usdtId)),
      AVector(zero, u256("5205392868397909311102813"), u256("5287773682"))
    ),
    emptyPool -> poolState(
      AVector(zero, byteVec(usdtId), byteVec(daiId)),
      AVector(zero, u256("1"), zero)
    )
  )

  private def poolState(immFields: AVector[Val], mutFields: AVector[Val]): ContractState =
    contractStateGen.sample.get.copy(immFields = immFields, mutFields = mutFields)

  val symbolNames = ListMap(
    "ALPH"    -> "alephium",
    "USDC"    -> "usd-coin",
    "USDCeth" -> "usd-coin",
    "USDT"    -> "tether",
    "WBTC"    -> "wrapped-bitcoin",
    "WETH"    -> "weth",
    "DAI"     -> "dai",
    "AYIN"    -> "ayin"
  )
  val currencies =
    ArraySeq("btc", "usd", "eur", "chf", "gbp", "idr", "vnd", "rub", "try", "cad", "aud")

  class CoingeckoMock(
      uri: InetAddress,
      port: Int
  ) extends ScalaFutures
      with BaseEndpoint
      with Server {

    private val vertx  = Vertx.vertx()
    private val router = Router.router(vertx)

    val routes: ArraySeq[Router => Route] =
      ArraySeq(
        route(
          baseEndpoint.get
            .in("exchange_rates")
            .out(jsonBody[ujson.Value])
            .serverLogicSuccess[Future] { _ =>
              Future.successful(ujson.read(exchangeRates))
            }
        ),
        route(
          baseEndpoint.get
            .in("coins")
            .in(path[String]("coin"))
            .in("market_chart")
            .in(query[String]("vs_currency"))
            .in(query[Int]("days"))
            .out(jsonBody[ujson.Value])
            .serverLogicSuccess[Future] { _ =>
              Future.successful(ujson.read(priceChart))
            }
        ),
        route(
          baseEndpoint.get
            .in("simple")
            .in("price")
            .in(query[List[String]]("ids"))
            .in(query[String]("vs_currencies"))
            .out(jsonBody[ujson.Value])
            .serverLogicSuccess[Future] { case (_, _) =>
              Future.successful(ujson.read(coingeckoPrices))
            }
        )
      )

    val server = vertx.createHttpServer().requestHandler(router)

    routes.foreach(route => route(router))

    server.listen(port, uri.getHostAddress).asScala.futureValue
  }

  class MobulaMock(
      uri: InetAddress,
      port: Int
  ) extends ScalaFutures
      with BaseEndpoint
      with Server {

    private val vertx  = Vertx.vertx()
    private val router = Router.router(vertx)

    val routes: ArraySeq[Router => Route] =
      ArraySeq(
        route(
          baseEndpoint.post
            .in("token")
            .in("price")
            .in(jsonBody[MobulaPriceRequest])
            .out(jsonBody[ujson.Value])
            .serverLogicSuccess[Future] { _ =>
              Future.successful(ujson.read(mobulaPrices))
            }
        )
      )

    val server = vertx.createHttpServer().requestHandler(router)

    routes.foreach(route => route(router))

    server.listen(port, uri.getHostAddress).asScala.futureValue
  }

  class TokenListMock(
      uri: InetAddress,
      port: Int
  ) extends ScalaFutures
      with BaseEndpoint
      with Server {

    private val vertx  = Vertx.vertx()
    private val router = Router.router(vertx)

    val routes: ArraySeq[Router => Route] =
      ArraySeq(
        route(
          baseEndpoint.get
            .out(jsonBody[ujson.Value])
            .serverLogicSuccess[Future] { _ =>
              Future.successful(ujson.read(tokenList))
            }
        )
      )

    val server = vertx.createHttpServer().requestHandler(router)

    routes.foreach(route => route(router))

    server.listen(port, uri.getHostAddress).asScala.futureValue
  }

  /** Alephium price is configured by both providers to validate CoinGecko priority for ALPH.
    * Wrapped Bitcoin is also configured by both providers to validate the default Mobula priority.
    */
  val coingeckoPrices: String = s"""{
      "alephium": {
        "usd": $alphPrice
      },
      "usd-coin": {
        "usd": $usdcPrice
      },
      "wrapped-bitcoin": {
        "usd": $wbtcCoingeckoPrice
      },
      "elexium": {
        "usd": 3.86
      }
    }"""

  def mobulaPrices: String = s"""{"payload": [
      {
        "priceUSD": $alphMobulaPrice,
        "liquidityUSD": 1000
      },
      {
        "priceUSD": $usdcPrice,
        "liquidityUSD": 99
      },
      {
        "priceUSD": 1.0001333774731636,
        "liquidityUSD": 1000
      },
      {
        "priceUSD": null,
        "liquidityUSD": null
      },
      {
        "priceUSD": $usdtPrice,
        "liquidityUSD": 1000
      },
      {
        "priceUSD": 2609.03101054154,
        "liquidityUSD": 10
      },
      {
        "priceUSD": $wbtcPrice,
        "liquidityUSD": 1000
      },
      {
        "priceUSD": $onionMobulaPrice,
        "liquidityUSD": 1000
      },
      {
        "priceUSD": $auraMobulaPrice,
        "liquidityUSD": 1000
      },
      {
        "priceUSD": 3.86,
        "liquidityUSD": 1000
      }
    ]
  }"""

  val exchangeRates: String = """
                {"rates":{"btc":{"name":"Bitcoin","unit":"BTC","value":1,"type":"crypto"},"eth":{"name":"Ether","unit":"ETH","value":18.801,"type":"crypto"},"ltc":{"name":"Litecoin","unit":"LTC","value":573.745,"type":"crypto"},"bch":{"name":"Bitcoin Cash","unit":"BCH","value":179.527,"type":"crypto"},"bnb":{"name":"Binance Coin","unit":"BNB","value":165.406,"type":"crypto"},"eos":{"name":"EOS","unit":"EOS","value":53351.744,"type":"crypto"},"xrp":{"name":"XRP","unit":"XRP","value":67207.986,"type":"crypto"},"xlm":{"name":"Lumens","unit":"XLM","value":336090.815,"type":"crypto"},"link":{"name":"Chainlink","unit":"LINK","value":2790.99,"type":"crypto"},"dot":{"name":"Polkadot","unit":"DOT","value":5794.625,"type":"crypto"},"yfi":{"name":"Yearn.finance","unit":"YFI","value":4.966,"type":"crypto"},"usd":{"name":"US Dollar","unit":"$","value":41819.856,"type":"fiat"},"aed":{"name":"United Arab Emirates Dirham","unit":"DH","value":153579.24,"type":"fiat"},"ars":{"name":"Argentine Peso","unit":"$","value":1.5327290981E7,"type":"fiat"},"aud":{"name":"Australian Dollar","unit":"A$","value":63701.636,"type":"fiat"},"bdt":{"name":"Bangladeshi Taka","unit":"৳","value":4598657.474,"type":"fiat"},"bhd":{"name":"Bahraini Dinar","unit":"BD","value":15761.903,"type":"fiat"},"bmd":{"name":"Bermudian Dollar","unit":"$","value":41819.856,"type":"fiat"},"brl":{"name":"Brazil Real","unit":"R$","value":206556.634,"type":"fiat"},"cad":{"name":"Canadian Dollar","unit":"CA$","value":56835.401,"type":"fiat"},"chf":{"name":"Swiss Franc","unit":"Fr.","value":36645.61,"type":"fiat"},"clp":{"name":"Chilean Peso","unit":"CLP$","value":3.6927769505E7,"type":"fiat"},"cny":{"name":"Chinese Yuan","unit":"¥","value":300153.654,"type":"fiat"},"czk":{"name":"Czech Koruna","unit":"Kč","value":947600.347,"type":"fiat"},"dkk":{"name":"Danish Krone","unit":"kr.","value":289229.513,"type":"fiat"},"eur":{"name":"Euro","unit":"€","value":38787.833,"type":"fiat"},"gbp":{"name":"British Pound Sterling","unit":"£","value":33332.307,"type":"fiat"},"hkd":{"name":"Hong Kong Dollar","unit":"HK$","value":326648.624,"type":"fiat"},"huf":{"name":"Hungarian Forint","unit":"Ft","value":1.4847928912E7,"type":"fiat"},"idr":{"name":"Indonesian Rupiah","unit":"Rp","value":6.52423787901E8,"type":"fiat"},"ils":{"name":"Israeli New Shekel","unit":"₪","value":154962.766,"type":"fiat"},"inr":{"name":"Indian Rupee","unit":"₹","value":3487625.505,"type":"fiat"},"jpy":{"name":"Japanese Yen","unit":"¥","value":6083576.315,"type":"fiat"},"krw":{"name":"South Korean Won","unit":"₩","value":5.5024642656E7,"type":"fiat"},"kwd":{"name":"Kuwaiti Dinar","unit":"KD","value":12895.027,"type":"fiat"},"lkr":{"name":"Sri Lankan Rupee","unit":"Rs","value":1.3690408443E7,"type":"fiat"},"mmk":{"name":"Burmese Kyat","unit":"K","value":8.7794804623E7,"type":"fiat"},"mxn":{"name":"Mexican Peso","unit":"MX$","value":727202.93,"type":"fiat"},"myr":{"name":"Malaysian Ringgit","unit":"RM","value":195905.116,"type":"fiat"},"ngn":{"name":"Nigerian Naira","unit":"₦","value":3.3043123054E7,"type":"fiat"},"nok":{"name":"Norwegian Krone","unit":"kr","value":458550.918,"type":"fiat"},"nzd":{"name":"New Zealand Dollar","unit":"NZ$","value":68239.759,"type":"fiat"},"php":{"name":"Philippine Peso","unit":"₱","value":2323378.814,"type":"fiat"},"pkr":{"name":"Pakistani Rupee","unit":"₨","value":1.1858350294E7,"type":"fiat"},"pln":{"name":"Polish Zloty","unit":"zł","value":168412.785,"type":"fiat"},"rub":{"name":"Russian Ruble","unit":"₽","value":3766359.071,"type":"fiat"},"sar":{"name":"Saudi Riyal","unit":"SR","value":156850.222,"type":"fiat"},"sek":{"name":"Swedish Krona","unit":"kr","value":438558.35,"type":"fiat"},"sgd":{"name":"Singapore Dollar","unit":"S$","value":56137.176,"type":"fiat"},"thb":{"name":"Thai Baht","unit":"฿","value":1493024.615,"type":"fiat"},"try":{"name":"Turkish Lira","unit":"₺","value":1214331.573,"type":"fiat"},"twd":{"name":"New Taiwan Dollar","unit":"NT$","value":1316269.438,"type":"fiat"},"uah":{"name":"Ukrainian hryvnia","unit":"₴","value":1547079.163,"type":"fiat"},"vef":{"name":"Venezuelan bolívar fuerte","unit":"Bs.F","value":4187.422,"type":"fiat"},"vnd":{"name":"Vietnamese đồng","unit":"₫","value":1.014922020096E9,"type":"fiat"},"zar":{"name":"South African Rand","unit":"R","value":793149.706,"type":"fiat"},"xdr":{"name":"IMF Special Drawing Rights","unit":"XDR","value":31450.079,"type":"fiat"},"xag":{"name":"Silver - Troy Ounce","unit":"XAG","value":1824.024,"type":"commodity"},"xau":{"name":"Gold - Troy Ounce","unit":"XAU","value":21.06,"type":"commodity"},"bits":{"name":"Bits","unit":"μBTC","value":1000000,"type":"crypto"},"sats":{"name":"Satoshi","unit":"sats","value":100000000,"type":"crypto"}}}
                """
  val priceChart: String    = """
{"prices":[[1702080000000,1.6446899669484214e-05],[1702166400000,1.9116562906218465e-05],[1702252800000,1.907096268974158e-05],[1702339200000,1.793183990141821e-05],[1702425600000,2.007992246841523e-05],[1702476909000,1.895741967034403e-05]],"market_caps":[[1702080000000,962.8363048250048],[1702166400000,1130.2772632375334],[1702252800000,1112.6226095555962],[1702339200000,1056.405418156789],[1702425600000,1169.6932210440375],[1702476909000,1112.06422242096]],"total_volumes":[[1702080000000,37.05462537510952],[1702166400000,36.88409762749114],[1702252800000,31.872659876055597],[1702339200000,28.975784486778313],[1702425600000,50.43927040460545],[1702476909000,36.16062757872036]]}
                """
  val tokenList: String = s"""{
      "networkId": 1,
      "tokens": [
        {
          "id": "$alphId",
          "symbol": "ALPH",
          "decimals": 18
        },
        {
          "id": "722954d9067c5a5ad532746a024f2a9d7a18ed9b90e27d0a3a504962160b5600",
          "symbol": "USDC",
          "decimals": 6
        },
        {
          "id": "1a281053ba8601a658368594da034c2e99a0fb951b86498d05e76aedfe666800",
          "symbol": "AYIN",
          "decimals": 18
        },
        {
          "id": "$daiId",
          "symbol": "DAI",
          "decimals": 18
        },
        {
          "id": "$usdtId",
          "symbol": "USDT",
          "decimals": 6
        },
        {
          "id": "19246e8c2899bc258a1156e08466e3cdd3323da756d8a543c7fc911847b96f00",
          "symbol": "WETH",
          "decimals": 18
        },
        {
          "id": "383bc735a4de6722af80546ec9eeb3cff508f2f68e97da19489ce69f3e703200",
          "symbol": "WBTC",
          "decimals": 8
        },
        {
          "id": "$onionId",
          "symbol": "ONION",
          "decimals": 18
        },
        {
          "id": "$auraId",
          "symbol": "AURA",
          "decimals": 18
        },
        {
          "id": "$exId",
          "symbol": "EX",
          "decimals": 18
        }
      ]
    }"""
}
