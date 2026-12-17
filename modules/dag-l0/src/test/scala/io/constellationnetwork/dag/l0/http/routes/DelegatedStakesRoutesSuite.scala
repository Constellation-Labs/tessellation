package io.constellationnetwork.dag.l0.http.routes

import cats.effect.{IO, Resource}
import cats.syntax.all._

import scala.collection.immutable.{SortedMap, SortedSet}

import io.constellationnetwork.dag.l0.infrastructure.rewards.GlobalDelegatedRewardsDistributor
import io.constellationnetwork.env.AppEnvironment
import io.constellationnetwork.json.JsonSerializer
import io.constellationnetwork.kernel._
import io.constellationnetwork.node.shared.config.DefaultDelegatedRewardsConfigProvider
import io.constellationnetwork.node.shared.domain.delegatedStake.UpdateDelegatedStakeValidator
import io.constellationnetwork.node.shared.domain.snapshot.storage.SnapshotStorage
import io.constellationnetwork.node.shared.infrastructure.node.NodeStorage
import io.constellationnetwork.schema._
import io.constellationnetwork.schema.balance.Balance
import io.constellationnetwork.schema.delegatedStake._
import io.constellationnetwork.schema.epoch.EpochProgress
import io.constellationnetwork.schema.node.NodeState
import io.constellationnetwork.schema.peer.PeerId
import io.constellationnetwork.security._
import io.constellationnetwork.security.hash.Hash
import io.constellationnetwork.security.key.ops.PublicKeyOps
import io.constellationnetwork.security.signature.{Signed, SignedValidator}

import eu.timepit.refined.auto._
import eu.timepit.refined.types.numeric.NonNegLong
import io.circe.Json
import org.http4s._
import org.http4s.circe.CirceEntityCodec._
import org.http4s.implicits._
import weaver.MutableIOSuite

object DelegatedStakesRoutesSuite extends MutableIOSuite {
  type Res = (JsonSerializer[IO], Hasher[IO], SecurityProvider[IO])

  def sharedResource: Resource[IO, Res] = for {
    sp <- SecurityProvider.forAsync[IO]
    implicit0(json: JsonSerializer[IO]) <- Resource.eval(JsonSerializer.forSync[IO])
  } yield (json, Hasher.forJson[IO], sp)

  test("info reports the withdrawal end epoch that applies to the next snapshot around the immediate withdrawal gate") { res =>
    implicit val (json, hasher, sp) = res
    val gate = 1000L
    val legacy = EpochProgress(25L)
    val startEpoch = EpochProgress(40L)
    for {
      delegatorKey <- KeyPairGenerator.makeKeyPair[IO]
      nodeKey <- KeyPairGenerator.makeKeyPair[IO]
      delegator = delegatorKey.getPublic.toAddress
      stake <- Signed.forAsyncHasher[IO, UpdateDelegatedStake.Create](
        UpdateDelegatedStake.Create(delegator, PeerId.fromPublic(nodeKey.getPublic), DelegatedStakeAmount(100L), tokenLockRef = Hash.empty),
        delegatorKey
      )
      info = GlobalSnapshotInfo.empty.copy(
        delegatedStakesWithdrawals = Some(
          SortedMap(
            delegator -> SortedSet(PendingDelegatedStakeWithdrawal(stake, Balance(7L), SnapshotOrdinal.unsafeApply(1L), startEpoch))
          )
        )
      )
      base <- GlobalIncrementalSnapshot.fromGlobalSnapshot[IO](GlobalSnapshot.mkGenesis(Map.empty, startEpoch))
      // Head at N-2: the next snapshot is below the gate. Head at N-1 or N: the next snapshot is at/after the gate.
      checks <- List(gate - 2L -> (startEpoch.value.value + legacy.value.value), gate - 1L -> 41L, gate -> 41L).traverse {
        case (head, expectedEnd) =>
          for {
            snapshot <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](
              base.copy(ordinal = SnapshotOrdinal.unsafeApply(head)),
              delegatorKey
            )
            routes <- makeRoutes(snapshot, info, legacy, SnapshotOrdinal.unsafeApply(gate))
            response <- routes.orNotFound.run(Request[IO](Method.GET, Uri.unsafeFromString(s"/delegated-stakes/${delegator.show}/info")))
            body <- response.as[Json]
            pending = body.hcursor.downField("pendingWithdrawals").downArray
          } yield
            expect
              .same(Status.Ok, response.status)
              .and(expect.same(Right(startEpoch.value.value), pending.get[Long]("withdrawalStartEpoch")))
              .and(expect.same(Right(expectedEnd), pending.get[Long]("withdrawalEndEpoch")))
      }
    } yield checks.reduce(_ and _)
  }

  private def makeRoutes(
    snapshot: Signed[GlobalIncrementalSnapshot],
    info: GlobalSnapshotInfo,
    legacy: EpochProgress,
    gate: SnapshotOrdinal
  )(implicit hasher: Hasher[IO], sp: SecurityProvider[IO]): IO[HttpRoutes[IO]] = {
    val storage = new SnapshotStorage[IO, GlobalIncrementalSnapshot, GlobalSnapshotInfo] {
      def prepend(s: Signed[GlobalIncrementalSnapshot], state: GlobalSnapshotInfo)(implicit h: Hasher[IO]): IO[Boolean] =
        IO.raiseError(new IllegalStateException("HTTP fixture does not prepend snapshots"))
      def head: IO[Option[(Signed[GlobalIncrementalSnapshot], GlobalSnapshotInfo)]] = IO.pure(Some((snapshot, info)))
      def headSnapshot: IO[Option[Signed[GlobalIncrementalSnapshot]]] = IO.pure(Some(snapshot))
      def get(ordinal: SnapshotOrdinal): IO[Option[Signed[GlobalIncrementalSnapshot]]] =
        IO.pure(Option.when(ordinal == snapshot.ordinal)(snapshot))
      def getHashed(ordinal: SnapshotOrdinal)(implicit hasher: Hasher[IO]): IO[Option[Hashed[GlobalIncrementalSnapshot]]] =
        get(ordinal).flatMap(_.traverse(_.toHashed[IO]))
      def get(hash: Hash): IO[Option[Signed[GlobalIncrementalSnapshot]]] =
        snapshot.toHashed[IO].map(s => Option.when(s.hash == hash)(snapshot))
      def getHash(ordinal: SnapshotOrdinal)(implicit h: Hasher[IO]): IO[Option[Hash]] = getHashed(ordinal)(h).map(_.map(_.hash))
    }
    val distributor = GlobalDelegatedRewardsDistributor.make[IO](AppEnvironment.Mainnet, DefaultDelegatedRewardsConfigProvider.getConfig())
    val stakeValidator = UpdateDelegatedStakeValidator.make[IO](
      SignedValidator.make[IO],
      None,
      epoch => DefaultDelegatedRewardsConfigProvider.metanomicsV2Active(AppEnvironment.Mainnet, epoch)
    )
    for {
      node <- NodeStorage.make[IO]
      _ <- node.setNodeState(NodeState.Ready)
    } yield
      DelegatedStakesRoutes[IO](
        _ => new Cell[IO, StackF, Unit, Either[CellError, Ω], Unit]((), _ => IO.pure(Right(Cell.NullTerminal)), identity),
        stakeValidator,
        storage,
        node,
        legacy,
        distributor,
        gate
      ).publicRoutes
  }
}
