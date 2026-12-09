package littlechasiu.ctm

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.css.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import littlechasiu.ctm.model.*
import java.io.Writer
import java.net.BindException

class Server {
  @OptIn(ExperimentalSerializationApi::class)
  val jsonPretty = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
  }

  var enable: Boolean = true
  var port: Int = 3876
  var mapStyle = MapStyle()
  var mapView = MapView()
  var dimensions = mapOf(
    "minecraft:overworld" to DimensionConfig(label = "Overworld"),
    "minecraft:the_nether" to DimensionConfig(label = "Nether"),
    "minecraft:the_end" to DimensionConfig(label = "End"),
  )
  var layers = mapOf(
    "tracks" to LayerConfig(label = "Tracks"),
    "blocks" to LayerConfig(label = "Track Occupancy"),
    "signals" to LayerConfig(label = "Signals"),
    "portals" to LayerConfig(label = "Portals"),
    "stations" to LayerConfig(label = "Stations"),
    "trains" to LayerConfig(label = "Trains"),
  )
  var combinedStations: Map<String, List<String>> = emptyMap()

  private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

  /**
   * Ktor binds the socket in a background coroutine, so a bind failure is
   * thrown from start() *and* escapes that coroutine. Without a handler the
   * escaped copy goes to the thread's uncaught-exception handler; route it to
   * our logger instead (bind failures are already reported by start()).
   */
  private val exceptionHandler = CoroutineExceptionHandler { _, e ->
    if (!e.isBindFailure()) {
      TrackMap.LOGGER.error("Create Track Map server error", e)
    }
  }

  fun start() {
    if (!enable) {
      TrackMap.LOGGER.info("Create Track Map server not starting since 'enable' is set to false")
      return
    }

    val s = embeddedServer(
      factory = CIO,
      rootConfig = serverConfig {
        parentCoroutineContext = exceptionHandler
        module {
          install(CORS) {
            anyHost()
          }
          mapRoutes()
        }
      },
    ) {
      connector { port = this@Server.port }
      // Without SO_REUSEADDR, Linux refuses to rebind the port for ~60s after a
      // restart or /ctm reload while map clients were connected (their sockets
      // linger in TIME_WAIT). This does not let us take a port another program
      // is actively listening on, on Linux or Windows.
      reuseAddress = true
    }

    try {
      s.start(false)
    } catch (e: Exception) {
      // Tear down the half-started application so nothing is left behind.
      runCatching { s.stop(0, 0) }
      if (e.isBindFailure()) {
        TrackMap.LOGGER.error(
          "Create Track Map: port $port is already in use by another program, so the map server " +
            "is not running. Free the port (or change 'server_port' in create-track-map.json), " +
            "then run /ctm reload."
        )
      } else {
        TrackMap.LOGGER.error("Failed to start Create Track Map server on port $port", e)
      }
      return
    }
    server = s
    TrackMap.LOGGER.info("Started Create Track Map server on port $port")
  }

  private fun Throwable.isBindFailure(): Boolean =
    generateSequence(this) { it.cause }.take(10).any { it is BindException }

  fun stop() {
    if (!enable) {
      return
    }

    val s = server ?: return
    TrackMap.LOGGER.info("Stopping Create Track Map server")
    s.stop(1000, 5000)
    server = null
  }

  private inline fun <reified T> Writer.writeSSE(obj: T) {
    val json = Json.encodeToString(obj)
    json.lines().forEach { line -> write("data: $line\n") }
    write("\n")
    flush()
  }

  private suspend inline fun <reified T> ApplicationCall.respondJSON(obj: T) {
    if (request.queryParameters.contains("pretty"))
      respondText(jsonPretty.encodeToString(obj))
    else
      respondText(Json.encodeToString(obj))
  }

  private suspend inline fun <reified T> ApplicationCall.respondSSE(
    initial: T,
    flow: Flow<T>
  ) {
    respondTextWriter(contentType = ContentType.Text.EventStream) {
      writeSSE(initial)
      flow.map { writeSSE(it) }.collect {}
    }
  }

  private suspend inline fun ApplicationCall.respondCSS(builder: CssBuilder.() -> Unit) {
    respondText(CssBuilder().apply(builder).toString(), ContentType.Text.CSS)
  }

  private fun CssBuilder.variables(vararg pairs: Pair<String, CssValue>) {
    pairs.forEach { (name, value) ->
      setCustomProperty(name, value)
    }
  }

  private val mapConfig: MapConfig
    get() =
      MapConfig(mapView, dimensions, layers, combinedStations)

  private fun Application.mapRoutes() {
    routing {
      staticResources(
        "/",
        "assets.littlechasiu.ctm.static",
        "index.html")

      get("/api/config.json") { call.respondJSON(mapConfig) }

      get("/api/style.css") {
        call.respondCSS {
          root {
            variables(
              "ui-font" to mapStyle.font.quoted,
              "map-background" to Color(mapStyle.colors.background),
              "track-occupied" to Color(mapStyle.colors.track.occupied),
              "track-reserved" to Color(mapStyle.colors.track.reserved),
              "track-free" to Color(mapStyle.colors.track.free),
              "signal-green" to Color(mapStyle.colors.signal.green),
              "signal-yellow" to Color(mapStyle.colors.signal.yellow),
              "signal-red" to Color(mapStyle.colors.signal.red),
              "signal-outline" to Color(mapStyle.colors.signal.outline),
              "portal-color" to Color(mapStyle.colors.portal.primary),
              "portal-outline" to Color(mapStyle.colors.portal.outline),
              "station-color" to Color(mapStyle.colors.station.primary),
              "station-outline" to Color(mapStyle.colors.station.outline),
              "train-color" to Color(mapStyle.colors.train),
              "lead-car-color" to Color(mapStyle.colors.leadCar),
              "route-color" to Color(mapStyle.colors.route),
              "board-background" to Color(mapStyle.colors.board.background),
              "board-header" to Color(mapStyle.colors.board.header),
              "board-text" to Color(mapStyle.colors.board.text),
              "board-time" to Color(mapStyle.colors.board.time),
              "board-estimated" to Color(mapStyle.colors.board.estimated),
            )
          }
        }
      }

      get("/api/network") { call.respondJSON(TrackMap.network) }
      get("/api/signals") { call.respondJSON(TrackMap.signals) }
      get("/api/blocks") { call.respondJSON(TrackMap.blocks) }
      get("/api/trains") { call.respondJSON(TrackMap.trains) }
      get("/api/board") { call.respondJSON(TrackMap.board) }

      get("/api/network.rt") {
        call.respondSSE(TrackMap.network, TrackMap.networkFlow)
      }
      get("/api/signals.rt") {
        call.respondSSE(TrackMap.signals, TrackMap.signalFlow)
      }
      get("/api/blocks.rt") {
        call.respondSSE(TrackMap.blocks, TrackMap.blockFlow)
      }
      get("/api/trains.rt") {
        call.respondSSE(TrackMap.trains, TrackMap.trainFlow)
      }
      get("/api/board.rt") {
        call.respondSSE(TrackMap.board, TrackMap.boardFlow)
      }
    }
  }
}
