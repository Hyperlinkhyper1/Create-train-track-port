package littlechasiu.ctm

import com.zurrtum.create.Create
import com.zurrtum.create.content.trains.entity.Train
import com.zurrtum.create.content.trains.display.GlobalTrainDisplayData
import com.zurrtum.create.content.trains.graph.TrackEdge
import com.zurrtum.create.content.trains.graph.TrackGraph
import com.zurrtum.create.content.trains.signal.SignalBlock.SignalType
import com.zurrtum.create.content.trains.signal.SignalBlockEntity.SignalState
import com.zurrtum.create.content.trains.signal.SignalBoundary
import com.zurrtum.create.content.trains.signal.SignalEdgeGroup
import com.zurrtum.create.content.trains.station.GlobalStation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import littlechasiu.ctm.model.*
import net.minecraft.world.phys.Vec3
import java.util.*
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class TrackWatcher() {
  var enable: Boolean = true
  var watchInterval: Duration = 0.5.seconds

  @Volatile
  private var stopping: Boolean = false
  private var thread: Thread? = null

  companion object {
    val RR = Create.RAILWAYS
  }

  fun start() {
    if (!enable) {
      return
    }

    thread = thread(name = "TrackMap watcher") {
      runBlocking {
        launch {
          watch()
        }
      }
    }
  }

  fun stop() {
    if (!enable) {
      return
    }

    stopping = true
    thread?.join()
    stopping = false
  }

  private suspend fun watch() {
    while (!stopping) {
      try {
        update()
      } catch (e: Exception) {
        TrackMap.LOGGER.warn("Exception during update loop")
        e.printStackTrace()
        continue
      }
      delay(watchInterval)
    }
  }

  val networkChannel = Channel<Network>(Channel.CONFLATED)
  val signalChannel = Channel<SignalStatus>(Channel.CONFLATED)
  val trainChannel = Channel<TrainStatus>(Channel.CONFLATED)
  val blockChannel = Channel<BlockStatus>(Channel.CONFLATED)
  val boardChannel = Channel<BoardStatus>(Channel.CONFLATED)

  data class CreateStation(
    val internal: GlobalStation,
    val edge: TrackEdge,
  ) {
    private val id: UUID get() = internal.id
    val name: String get() = internal.name
    private val dimension get() = edge.node1.location.dimension.string
    private val location get() = internal.locationOn(edge)
    private val angle get() = internal.angleOn(edge)
    private val assembling get() = internal.assembling

    override fun equals(other: Any?) =
      other != null && javaClass == other.javaClass &&
        internal == (other as CreateStation).internal &&
        edge == other.edge

    override fun hashCode() = internal.hashCode()

    val sendable
      get() =
        Station(
          id = id,
          name = name,
          dimension = dimension,
          location = location.sendable,
          angle = angle,
          assembling = assembling,
        )
  }

  data class CreateSignal(
    private val internal: SignalBoundary,
    private val edge: TrackEdge,
  ) {
    private val id: UUID get() = internal.id
    private val dimension get() = edge.node1.location.dimension.string
    private val location: Vec3 get() = internal.locationOn(edge)
    private val forwardAngle get() = internal.angleOn(edge)
    private val reverseAngle get() = forwardAngle + 180

    private val forwardType: SignalType? get() = internal.types.first
    private val reverseType: SignalType? get() = internal.types.second
    private val forwardState: SignalState? get() = internal.cachedStates.first
    private val reverseState: SignalState? get() = internal.cachedStates.second
    private val forwardGroup: SignalEdgeGroup? get() = RR.signalEdgeGroups[internal.groups.first]
    private val reverseGroup: SignalEdgeGroup? get() = RR.signalEdgeGroups[internal.groups.second]

    private var forwardSegment: Track? = null
    private var reverseSegment: Track? = null

    init {
      // position is measured from the primary end of the edge (see
      // TrackEdgePoint.getLocationOn), so flip it into a distance from node1.
      val distFromNode1 = if (internal.isPrimary(edge.node1)) {
        edge.length - internal.position
      } else {
        internal.position
      }
      val (fwd, rev) = edge.path.divideAt(distFromNode1 / edge.length)
      this.forwardSegment = fwd
      this.reverseSegment = rev
    }

    override fun equals(other: Any?) =
      other != null && javaClass == other.javaClass &&
        internal == (other as CreateSignal).internal &&
        edge == other.edge

    override fun hashCode() = internal.hashCode()

    val sendable
      get() =
        Signal(
          id = id,
          dimension = dimension,
          location = location.sendable,
          forward = when (forwardState) {
            null -> null
            SignalState.INVALID -> null
            else -> SignalSide(
              type = forwardType!!,
              state = forwardState!!,
              angle = forwardAngle,
              block = forwardGroup?.id,
            )
          },
          reverse = when (reverseState) {
            null -> null
            SignalState.INVALID -> null
            else -> SignalSide(
              type = reverseType!!,
              state = reverseState!!,
              angle = reverseAngle,
              block = reverseGroup?.id,
            )
          },
        )
  }

  data class CreateSignalBlock(
    private val internal: SignalEdgeGroup,
  ) {
    private val id: UUID get() = internal.id
    private val occupied: Boolean get() = RR.trains.values.any { it.occupiedSignalBlocks.containsKey(id) }
    private val reserved: Boolean get() = RR.trains.values.any { it.reservedSignalBlocks.contains(id) }

    val segments = mutableListOf<Track>()
    val portals = mutableSetOf<Portal>()

    override fun equals(other: Any?) =
      other != null && javaClass == other.javaClass &&
        internal == (other as CreateSignalBlock).internal &&
        segments == other.segments

    override fun hashCode() = internal.hashCode()

    val sendable
      get() =
        Block(
          id = id,
          occupied = occupied,
          reserved = reserved,
          segments = segments.map { it.sendable },
        )
  }

  // Snapshots are swapped wholesale each update; HTTP threads read them
  // concurrently, so they must never be mutated in place.
  private var edges: Set<TrackEdge> = emptySet()
  private var signals: Set<CreateSignal> = emptySet()
  private var stations: Set<CreateStation> = emptySet()
  private var trains: Set<Train> = emptySet()
  private var blocks: Map<UUID, CreateSignalBlock> = emptyMap()

  // Station name -> the track edge it sits on, rebuilt each tick so route
  // pathfinding does not have to scan the station set per train.
  private var stationEdgeMap: Map<String, TrackEdge> = emptyMap()
  val stationEdges: Map<String, TrackEdge> get() = stationEdgeMap

  // Create rebuilds its prediction map on the server thread every 100 ticks; if
  // we read it mid-rebuild we keep the previous snapshot rather than dropping a
  // frame of the board.
  private var lastBoards: List<StationBoard> = emptyList()

  fun portalsInBlock(block: UUID): Collection<Portal> =
    blocks[block]?.portals ?: listOf()

  val network
    get() = run {
      val sendables = edges.map { it.sendable }
      Network(
        tracks = sendables.filterIsInstance<Edge>(),
        portals = sendables.filterIsInstance<Portal>(),
        stations = stations.map { it.sendable }.toList(),
      )
    }

  val signalStatus
    get() =
      SignalStatus(
        signals = signals.map { it.sendable }.toList(),
      )

  val blockStatus
    get() =
      BlockStatus(
        blocks = blocks.values.map { it.sendable }.toList()
      )

  val trainStatus
    get() =
      TrainStatus(
        trains = trains.map { it.sendable }.toList(),
      )

  val boardStatus: BoardStatus
    get() {
      try {
        lastBoards = GlobalTrainDisplayData.statusByDestination.entries
          .mapNotNull { (station, predictions) ->
            if (station == null) return@mapNotNull null
            StationBoard(
              station = station,
              entries = predictions.toList()
                .sortedBy { it.ticks }
                .mapNotNull { p ->
                  val train = p.train ?: return@mapNotNull null
                  BoardEntry(
                    trainId = train.id,
                    train = train.name.string,
                    ticks = p.ticks,
                    destination = p.scheduleTitle?.string ?: "",
                    // Only the stop the train is actively navigating to has a
                    // real ETA; anything further down its schedule is a guess.
                    estimated = train.navigation?.destination?.name != station,
                  )
                },
            )
          }
      } catch (e: ConcurrentModificationException) {
        // keep lastBoards
      }
      return BoardStatus(boards = lastBoards)
    }

  private suspend fun update() {
    val networkEdges = mutableMapOf<TrackGraph, Set<TrackEdge>>()
    val thisEdges = mutableSetOf<TrackEdge>()
    val thisSignals = mutableSetOf<CreateSignal>()
    val thisStations = mutableSetOf<CreateStation>()

    RR.trackNetworks.forEach { (_, net) ->
      // Track topology
      // TrackGraph.nodes is a public Map<TrackNodeLocation, TrackNode> field in Create 6,
      // so read the nodes straight out of it instead of looking each location up again.
      val netNodes = net.nodes.values.toList()
      val netEdges = netNodes.mapNotNull { net.getConnectionsFrom(it) }
        .flatMap { it.values }
      thisEdges.addAll(netEdges)

      networkEdges[net] = netEdges.toSet()
    }

    // Signals and stations
    thisEdges.forEach { edge ->
      edge.edgeData.points.forEach { pt ->
        when (pt) {
          is GlobalStation -> thisStations.add(CreateStation(pt, edge))
          is SignalBoundary -> thisSignals.add(CreateSignal(pt, edge))
        }
      }
    }

    if (edges != thisEdges) {
      // Track topology changed; predicted routes are no longer trustworthy.
      TrainRouting.invalidate()
    }

    edges = thisEdges
    signals = thisSignals
    stations = thisStations
    stationEdgeMap = thisStations.associate { it.name to it.edge }

    // Signal blocks / track occupancy
    val thisBlocks = mutableMapOf<UUID, CreateSignalBlock>()
    RR.signalEdgeGroups.forEach { (_, grp) ->
      thisBlocks[grp.id] = CreateSignalBlock(grp)
    }

    RR.trackNetworks.forEach { (_, net) ->
      networkEdges[net]?.forEach { edge ->
        if (edge.isInterDimensional) {
          (edge.sendable as? Portal)?.let { portal ->
            thisBlocks[edge.edgeData.getEffectiveEdgeGroupId(net)]?.portals?.add(portal)
          }
        } else {
          if (edge.edgeData.hasSignalBoundaries()) {
            val signals =
              edge.edgeData.points.filterIsInstance<SignalBoundary>()
                .sortedBy {
                  if (it.isPrimary(edge.node2)) it.position
                  else edge.length - it.position
                }
            if (signals.isEmpty()) {
              return@forEach
            }

            val path = edge.path
            val segments = mutableListOf<Track>()

            segments.add(
              path.divideAt(
                (
                  if (signals[0].isPrimary(edge.node2)) signals[0].position
                  else edge.length - signals[0].position
                  ) / edge.length
              ).first
            )

            signals.windowed(2).forEach { sigs ->
              val leftSig = sigs[0]
              val rightSig = sigs[1]
              val (rest, _) = path.divideAt(
                (if (rightSig.isPrimary(edge.node2)) rightSig.position
                else edge.length - rightSig.position) / edge.length
              )
              val (_, seg) = rest.divideAt(
                (if (leftSig.isPrimary(edge.node2)) leftSig.position
                else edge.length - leftSig.position) / edge.length
              )
              segments.add(seg)
            }

            segments.add(
              path.divideAt(
                (
                  if (signals.last()
                      .isPrimary(edge.node2)
                  ) signals.last().position
                  else edge.length - signals.last().position
                  ) / edge.length
              ).second
            )

            segments.windowed(2).zip(signals).forEach { (segs, sig) ->
              val leftSeg = segs[0]
              val rightSeg = segs[1]

              thisBlocks[sig.getGroup(edge.node1)]?.segments?.add(leftSeg)
              thisBlocks[sig.getGroup(edge.node2)]?.segments?.add(rightSeg)
            }
          } else {
            thisBlocks[edge.edgeData.getEffectiveEdgeGroupId(net)]?.segments?.add(
              edge.path
            )
          }
        }
      }
    }
    blocks = thisBlocks

    // Trains
    trains = RR.trains.values.toSet()

    TrainRouting.forget(trains.map { it.id }.toSet())

    networkChannel.send(network)
    signalChannel.send(signalStatus)
    blockChannel.send(blockStatus)
    trainChannel.send(trainStatus)
    boardChannel.send(boardStatus)
  }
}
