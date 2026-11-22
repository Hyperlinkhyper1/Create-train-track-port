package littlechasiu.ctm.model

import com.zurrtum.create.content.trains.signal.SignalBlock.SignalType
import com.zurrtum.create.content.trains.signal.SignalBlockEntity.SignalState
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.util.*

object UUIDSerializer : KSerializer<UUID> {
  override val descriptor =
    PrimitiveSerialDescriptor("UUID", PrimitiveKind.STRING)

  override fun deserialize(decoder: Decoder): UUID {
    return UUID.fromString(decoder.decodeString())
  }

  override fun serialize(encoder: Encoder, value: UUID) {
    encoder.encodeString(value.toString())
  }
}

@Serializable
data class Point(
  val x: Double,
  val y: Double,
  val z: Double,
)

@Serializable
data class Path(
  val start: Point,
  val firstControlPoint: Point,
  val secondControlPoint: Point,
  val end: Point,
)

@Serializable
data class Edge(
  val dimension: String,
  val path: List<Point>,
)

@Serializable
data class DimensionLocation(
  val dimension: String,
  val location: Point
)

@Serializable
data class Portal(
  val from: DimensionLocation,
  val to: DimensionLocation,
)

@Serializable
data class Station(
  @Serializable(with = UUIDSerializer::class)
  val id: UUID,
  val name: String,
  val dimension: String,
  val location: Point,
  val angle: Double,
  val assembling: Boolean,
)

@Serializable
data class SignalSide(
  val type: SignalType,
  val state: SignalState,
  val angle: Double,
  @Serializable(with = UUIDSerializer::class)
  val block: UUID?,
)

@Serializable
data class Network(
  val tracks: List<Edge>,
  val portals: List<Portal>,
  val stations: List<Station>,
)

@Serializable
data class Signal(
  @Serializable(with = UUIDSerializer::class)
  val id: UUID,
  val dimension: String,
  val location: Point,
  val forward: SignalSide?,
  val reverse: SignalSide?,
)

@Serializable
data class SignalStatus(
  val signals: List<Signal>,
)

@Serializable
data class Block(
  @Serializable(with = UUIDSerializer::class)
  val id: UUID,
  val occupied: Boolean,
  val reserved: Boolean,
  val segments: List<Edge>,
)

@Serializable
data class BlockStatus(
  val blocks: List<Block>
)

@Serializable
data class TrainCar(
  val id: Int,
  val leading: DimensionLocation? = null,
  val trailing: DimensionLocation? = null,
  val portal: Portal? = null,
)

@Serializable
data class CreateTrain(
  @Serializable(with = UUIDSerializer::class)
  val id: UUID,
  val name: String,
  val owner: String?,
  val cars: List<TrainCar>,
  val backwards: Boolean,
  val stopped: Boolean,
  val destination: String? = null,
  val schedule: List<ScheduleStop> = emptyList(),
  val route: List<RouteLeg> = emptyList(),
)

@Serializable
data class TrainStatus(
  val trains: List<CreateTrain>,
)

// A single stop in a train's schedule. `station` is the raw destination filter
// from the schedule entry, which may be a glob such as "Harbor *".
@Serializable
data class ScheduleStop(
  val index: Int,
  val station: String,
  val current: Boolean,
)

// One leg of a train's route: the track geometry between two consecutive stops.
// The leg the train is actually driving right now is marked `current` and comes
// straight out of Create's navigation; every other leg is our own pathfinding
// and is therefore a prediction.
@Serializable
data class RouteLeg(
  val from: String?,
  val to: String,
  val current: Boolean,
  val edges: List<Edge>,
)

// One row of a station departure board, mirroring Create's own station summary
// display. `ticks` counts down to arrival; `estimated` marks rows that come from
// a train's *future* schedule entries rather than its active navigation.
@Serializable
data class BoardEntry(
  @Serializable(with = UUIDSerializer::class)
  val trainId: UUID,
  val train: String,
  val ticks: Int,
  val destination: String,
  val estimated: Boolean,
)

@Serializable
data class StationBoard(
  val station: String,
  val entries: List<BoardEntry>,
)

@Serializable
data class BoardStatus(
  val boards: List<StationBoard>,
)
