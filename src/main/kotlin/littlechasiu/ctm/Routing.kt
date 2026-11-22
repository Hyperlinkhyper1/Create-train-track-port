package littlechasiu.ctm

import com.zurrtum.create.catnip.data.Couple
import com.zurrtum.create.content.trains.entity.Navigation
import com.zurrtum.create.content.trains.entity.Train
import com.zurrtum.create.content.trains.graph.TrackEdge
import com.zurrtum.create.content.trains.graph.TrackGraph
import com.zurrtum.create.content.trains.graph.TrackNode
import com.zurrtum.create.content.trains.schedule.destination.DestinationInstruction
import littlechasiu.ctm.model.Edge
import littlechasiu.ctm.model.RouteLeg
import littlechasiu.ctm.model.ScheduleStop
import java.util.PriorityQueue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Builds the highlightable route for a train.
 *
 * The leg the train is currently driving is exact: it is read straight out of
 * Create's own [Navigation]. Every other leg is a *prediction* produced by our
 * own shortest-path search over the track graph, and can differ from the route
 * Create eventually picks, since it does not model signal direction, turn
 * restrictions or reversal rules.
 */
object TrainRouting {
  // Navigation.currentPath is package-private. A single field does not justify
  // shipping an access widener, so read it reflectively and degrade gracefully
  // if a future Create version makes that impossible.
  private val currentPathField by lazy {
    try {
      Navigation::class.java.getDeclaredField("currentPath")
        .apply { isAccessible = true }
    } catch (e: Exception) {
      TrackMap.LOGGER.warn(
        "Cannot read Navigation.currentPath; the active leg of train routes " +
          "will be predicted instead of exact"
      )
      null
    }
  }

  @Suppress("UNCHECKED_CAST")
  private fun activePath(nav: Navigation): List<Couple<TrackNode>> =
    try {
      currentPathField?.get(nav) as? List<Couple<TrackNode>> ?: emptyList()
    } catch (e: Exception) {
      emptyList()
    }

  // Pathfinding every future leg on every watch tick would be ruinous, so the
  // finished route is cached and only rebuilt when the train's schedule
  // position or destination actually moves on.
  private data class CacheKey(
    val stops: List<String>,
    val entry: Int,
    val destination: String?,
  )

  private val cache = ConcurrentHashMap<UUID, Pair<CacheKey, List<RouteLeg>>>()

  fun forget(live: Set<UUID>) {
    cache.keys.retainAll(live)
  }

  /** Called when the track topology changes; cached predictions are stale. */
  fun invalidate() {
    cache.clear()
  }

  private fun globToRegex(glob: String): Regex {
    val sb = StringBuilder()
    glob.forEach { c ->
      when (c) {
        '*' -> sb.append(".*")
        '?' -> sb.append('.')
        else -> sb.append(Regex.escape(c.toString()))
      }
    }
    return Regex(sb.toString(), RegexOption.IGNORE_CASE)
  }

  /** Station names known to the watcher, resolved against a schedule's glob. */
  private fun resolve(filter: String, known: Map<String, TrackEdge>): String? {
    known[filter]?.let { return filter }
    val re = globToRegex(filter)
    return known.keys.filter { re.matches(it) }.minOrNull()
  }

  fun scheduleOf(train: Train): List<ScheduleStop> {
    val runtime = train.runtime ?: return emptyList()
    val schedule = runtime.schedule ?: return emptyList()
    return schedule.entries.mapIndexedNotNull { i, entry ->
      val instruction = entry.instruction as? DestinationInstruction
        ?: return@mapIndexedNotNull null
      ScheduleStop(
        index = i,
        station = instruction.filter,
        current = i == runtime.currentEntry,
      )
    }
  }

  // Resolved via getConnectionsFrom rather than getConnection(Couple), whose
  // Java generics do not line up with Kotlin's non-null Couple<T : Any>.
  private fun edgesFor(
    graph: TrackGraph,
    path: List<Couple<TrackNode>>,
  ): List<Edge> =
    path.mapNotNull { couple ->
      val (from, to) = couple
      graph.getConnectionsFrom(from)?.get(to)
    }
      .filter { !it.isInterDimensional }
      .map { it.path.sendable }

  private fun reconstruct(
    prev: Map<TrackNode, Pair<TrackNode, TrackEdge>>,
    end: TrackNode,
  ): List<TrackEdge> {
    val out = mutableListOf<TrackEdge>()
    var node = end
    while (true) {
      val (from, edge) = prev[node] ?: break
      out.add(edge)
      node = from
    }
    return out.reversed()
  }

  /**
   * Shortest path over the track graph, weighted by edge length. Undirected and
   * signal-agnostic, which is why the legs it produces are labelled predictions.
   */
  private fun search(
    graph: TrackGraph,
    from: TrackNode,
    to: Set<TrackNode>,
    nodeBudget: Int = 5000,
  ): List<TrackEdge> {
    if (from in to) return emptyList()

    val dist = mutableMapOf(from to 0.0)
    val prev = mutableMapOf<TrackNode, Pair<TrackNode, TrackEdge>>()
    val queue = PriorityQueue<Pair<TrackNode, Double>>(compareBy { it.second })
    queue.add(from to 0.0)

    var visited = 0
    while (queue.isNotEmpty()) {
      val (node, d) = queue.poll()
      if (d > (dist[node] ?: Double.MAX_VALUE)) continue
      if (node in to) return reconstruct(prev, node)
      if (visited++ > nodeBudget) break

      graph.getConnectionsFrom(node)?.forEach { (next, edge) ->
        val nd = d + edge.length
        if (nd < (dist[next] ?: Double.MAX_VALUE)) {
          dist[next] = nd
          prev[next] = node to edge
          queue.add(next to nd)
        }
      }
    }
    return emptyList()
  }

  private fun predictLeg(
    graph: TrackGraph,
    from: TrackEdge,
    to: TrackEdge,
  ): List<Edge> =
    search(graph, from.node2, setOf(to.node1, to.node2))
      .filter { !it.isInterDimensional }
      .map { it.path.sendable }

  /**
   * The full schedule loop for [train]: the active leg first, then every
   * remaining stop in schedule order, wrapping around for cyclic schedules.
   */
  fun routeOf(train: Train, stationEdges: Map<String, TrackEdge>): List<RouteLeg> {
    val graph = train.graph ?: return emptyList()
    val nav = train.navigation
    val stops = scheduleOf(train)
    if (stops.isEmpty()) return emptyList()

    val runtime = train.runtime
    val destination = nav?.destination?.name

    val key = CacheKey(
      stops = stops.map { it.station },
      entry = runtime?.currentEntry ?: -1,
      destination = destination,
    )
    cache[train.id]?.let { (cached, legs) -> if (cached == key) return legs }

    val legs = mutableListOf<RouteLeg>()

    // Active leg, exact, from Create's navigation.
    var cursor: String? = null
    if (nav != null && destination != null) {
      val edges = edgesFor(graph, activePath(nav))
      if (edges.isNotEmpty()) {
        legs.add(RouteLeg(from = null, to = destination, current = true, edges = edges))
      }
      cursor = destination
    }

    // Remaining stops, predicted. Start after the entry the train is on and walk
    // the schedule forward, wrapping once for cyclic schedules. With no current
    // entry (-1), start from the first stop.
    val startIndex = stops.indexOfFirst { it.current }
    val ordered = if (runtime?.schedule?.cyclic == true) {
      (1..stops.size).map { stops[((startIndex + it) % stops.size + stops.size) % stops.size] }
    } else {
      stops.drop(startIndex + 1)
    }

    ordered.forEach { stop ->
      val toName = resolve(stop.station, stationEdges) ?: return@forEach
      val fromName = cursor
      val fromEdge = fromName?.let { stationEdges[it] }
      val toEdge = stationEdges[toName]
      if (fromEdge != null && toEdge != null && fromName != toName) {
        val edges = predictLeg(graph, fromEdge, toEdge)
        if (edges.isNotEmpty()) {
          legs.add(
            RouteLeg(from = fromName, to = toName, current = false, edges = edges)
          )
        }
      }
      cursor = toName
    }

    cache[train.id] = key to legs
    return legs
  }
}
