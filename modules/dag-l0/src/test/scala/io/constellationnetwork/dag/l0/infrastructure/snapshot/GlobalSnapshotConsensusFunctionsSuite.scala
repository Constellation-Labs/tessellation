package io.constellationnetwork.dag.l0.infrastructure.snapshot

import java.util.UUID

import cats.data.Validated.Valid
import cats.data.{NonEmptyList, NonEmptySet, ValidatedNec}
import cats.effect._
import cats.effect.std.Supervisor
import cats.implicits.none
import cats.syntax.all._

import scala.collection.immutable.{SortedMap, SortedSet}
import scala.reflect.runtime.universe.TypeTag

import io.constellationnetwork.currency.schema.currency.SnapshotFee
import io.constellationnetwork.dag.l0.dagL0KryoRegistrar
import io.constellationnetwork.dag.l0.domain.snapshot.programs.{
  GlobalSnapshotEventCutter,
  SnapshotBinaryFeeCalculator,
  UpdateNodeParametersCutter
}
import io.constellationnetwork.dag.l0.infrastructure.rewards.GlobalDelegatedRewardsDistributor
import io.constellationnetwork.dag.l0.infrastructure.snapshot.event.{AllowSpendEvent, GlobalSnapshotEvent, StateChannelEvent}
import io.constellationnetwork.env.AppEnvironment
import io.constellationnetwork.env.AppEnvironment.Dev
import io.constellationnetwork.ext.cats.effect.ResourceIO
import io.constellationnetwork.ext.cats.syntax.next.catsSyntaxNext
import io.constellationnetwork.json.JsonSerializer
import io.constellationnetwork.kryo.KryoSerializer
import io.constellationnetwork.node.shared.config.types._
import io.constellationnetwork.node.shared.config.{
  DefaultDelegatedRewardsConfigProvider,
  DelegatedRewardsConfigProvider,
  DelegatedStakeRewardBackpay
}
import io.constellationnetwork.node.shared.domain.block.processing._
import io.constellationnetwork.node.shared.domain.delegatedStake.{
  UpdateDelegatedStakeAcceptanceManager,
  UpdateDelegatedStakeAcceptanceResult,
  UpdateDelegatedStakeValidator
}
import io.constellationnetwork.node.shared.domain.fork.ForkInfo
import io.constellationnetwork.node.shared.domain.gossip.Gossip
import io.constellationnetwork.node.shared.domain.node.{UpdateNodeParametersAcceptanceManager, UpdateNodeParametersValidator}
import io.constellationnetwork.node.shared.domain.nodeCollateral.{UpdateNodeCollateralAcceptanceManager, UpdateNodeCollateralValidator}
import io.constellationnetwork.node.shared.domain.priceOracle.{PriceStateUpdater, PricingUpdateValidator}
import io.constellationnetwork.node.shared.domain.rewards.Rewards
import io.constellationnetwork.node.shared.domain.snapshot.services.GlobalL0Service
import io.constellationnetwork.node.shared.domain.statechannel.StateChannelAcceptanceResult
import io.constellationnetwork.node.shared.domain.statechannel.StateChannelAcceptanceResult.CurrencySnapshotWithState
import io.constellationnetwork.node.shared.domain.swap.AllowSpendChainValidator.AllowSpendNel
import io.constellationnetwork.node.shared.domain.swap.SpendActionValidator
import io.constellationnetwork.node.shared.domain.swap.block._
import io.constellationnetwork.node.shared.domain.tokenlock.block._
import io.constellationnetwork.node.shared.infrastructure.consensus.trigger
import io.constellationnetwork.node.shared.infrastructure.consensus.trigger.{ConsensusTrigger, EventTrigger, TimeTrigger}
import io.constellationnetwork.node.shared.infrastructure.metrics.Metrics
import io.constellationnetwork.node.shared.infrastructure.snapshot._
import io.constellationnetwork.node.shared.nodeSharedKryoRegistrar
import io.constellationnetwork.schema.ID.Id
import io.constellationnetwork.schema._
import io.constellationnetwork.schema.address.Address
import io.constellationnetwork.schema.balance.{Amount, Balance}
import io.constellationnetwork.schema.delegatedStake._
import io.constellationnetwork.schema.epoch.EpochProgress
import io.constellationnetwork.schema.node._
import io.constellationnetwork.schema.peer.PeerId
import io.constellationnetwork.schema.round.RoundId
import io.constellationnetwork.schema.swap._
import io.constellationnetwork.schema.tokenLock._
import io.constellationnetwork.schema.transaction.TransactionAmount
import io.constellationnetwork.security._
import io.constellationnetwork.security.hash.Hash
import io.constellationnetwork.security.hex.Hex
import io.constellationnetwork.security.key.ops.PublicKeyOps
import io.constellationnetwork.security.signature.Signed.forAsyncHasher
import io.constellationnetwork.security.signature.SignedValidator.SignedValidationErrorOr
import io.constellationnetwork.security.signature.signature.{Signature, SignatureProof}
import io.constellationnetwork.security.signature.{Signed, SignedValidator}
import io.constellationnetwork.statechannel.{StateChannelOutput, StateChannelSnapshotBinary, StateChannelValidationType}
import io.constellationnetwork.syntax.sortedCollection._

import eu.timepit.refined.auto._
import eu.timepit.refined.types.numeric.{NonNegLong, PosInt, PosLong}
import io.circe.Encoder
import org.scalacheck.Gen
import weaver.MutableIOSuite
import weaver.scalacheck.Checkers

object GlobalSnapshotConsensusFunctionsSuite extends MutableIOSuite with Checkers {

  type Res = (Supervisor[IO], KryoSerializer[IO], JsonSerializer[IO], Hasher[IO], SecurityProvider[IO], Metrics[IO])

  def mkMockGossip[B](spreadRef: Ref[IO, List[B]]): Gossip[IO] =
    new Gossip[IO] {
      override def spread[A: TypeTag: Encoder](rumorContent: A): IO[Unit] =
        spreadRef.update(rumorContent.asInstanceOf[B] :: _)

      override def spreadCommon[A: TypeTag: Encoder](rumorContent: A): IO[Unit] =
        IO.raiseError(new Exception("spreadCommon: Unexpected call"))
    }

  def mkSignedArtifacts()(
    implicit sp: SecurityProvider[IO],
    h: Hasher[IO]
  ): IO[(Signed[GlobalSnapshotArtifact], Signed[GlobalSnapshot])] = for {
    keyPair <- KeyPairGenerator.makeKeyPair[IO]

    genesis = GlobalSnapshot.mkGenesis(Map.empty, EpochProgress.MinValue)
    signedGenesis <- Signed.forAsyncHasher[IO, GlobalSnapshot](genesis, keyPair)

    lastArtifact <- GlobalIncrementalSnapshot.fromGlobalSnapshot[IO](signedGenesis.value)
    signedLastArtifact <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](lastArtifact, keyPair)
  } yield (signedLastArtifact, signedGenesis)

  def sharedResource: Resource[IO, Res] = for {
    supervisor <- Supervisor[IO]
    implicit0(ks: KryoSerializer[IO]) <- KryoSerializer.forAsync[IO](nodeSharedKryoRegistrar ++ dagL0KryoRegistrar)
    sp <- SecurityProvider.forAsync[IO]
    implicit0(j: JsonSerializer[IO]) <- JsonSerializer.forSync[IO].asResource
    h = Hasher.forJson[IO]
    m <- Metrics.forAsync[IO](Seq(("application", name)))

  } yield (supervisor, ks, j, h, sp, m)

  val bam: BlockAcceptanceManager[IO] = new BlockAcceptanceManager[IO] {

    override def acceptBlocksIteratively(
      blocks: List[Signed[Block]],
      context: BlockAcceptanceContext[IO],
      ordinal: SnapshotOrdinal,
      shouldValidateCollateral: Boolean = true
    )(implicit hasher: Hasher[F]): IO[BlockAcceptanceResult] =
      BlockAcceptanceResult(
        BlockAcceptanceContextUpdate.empty,
        List.empty,
        List.empty
      ).pure[IO]

    override def acceptBlock(
      block: Signed[Block],
      context: BlockAcceptanceContext[IO],
      ordinal: SnapshotOrdinal,
      shouldValidateCollateral: Boolean = true
    )(implicit hasher: Hasher[F]): IO[Either[BlockNotAcceptedReason, (BlockAcceptanceContextUpdate, UsageCount)]] = ???

  }

  val asbam: AllowSpendBlockAcceptanceManager[IO] = new AllowSpendBlockAcceptanceManager[IO] {
    override def acceptBlock(
      block: Signed[swap.AllowSpendBlock],
      context: AllowSpendBlockAcceptanceContext[IO],
      snapshotOrdinal: SnapshotOrdinal,
      shouldValidateCollateral: Boolean = true,
      lastGlobalSnapshotEpochProgress: Option[EpochProgress],
      creditDestination: Boolean = false
    )(implicit hasher: Hasher[IO]): IO[Either[AllowSpendBlockNotAcceptedReason, AllowSpendBlockAcceptanceContextUpdate]] = ???

    override def acceptBlocksIteratively(
      blocks: List[Signed[swap.AllowSpendBlock]],
      context: AllowSpendBlockAcceptanceContext[IO],
      snapshotOrdinal: SnapshotOrdinal,
      shouldValidateCollateral: Boolean = true,
      lastGlobalSnapshotEpochProgress: Option[EpochProgress],
      creditDestination: Boolean = false
    )(implicit hasher: Hasher[IO]): IO[AllowSpendBlockAcceptanceResult] =
      AllowSpendBlockAcceptanceResult(
        AllowSpendBlockAcceptanceContextUpdate.empty,
        List.empty,
        List.empty
      ).pure[IO]
  }

  val tlbam: TokenLockBlockAcceptanceManager[IO] = new TokenLockBlockAcceptanceManager[IO] {
    override def acceptBlock(
      block: Signed[TokenLockBlock],
      context: TokenLockBlockAcceptanceContext[IO],
      snapshotOrdinal: SnapshotOrdinal,
      shouldValidateCollateral: Boolean = true,
      lastGlobalSnapshotEpochProgress: Option[EpochProgress]
    )(implicit hasher: Hasher[IO]): IO[Either[TokenLockBlockNotAcceptedReason, TokenLockBlockAcceptanceContextUpdate]] = ???

    override def acceptBlocksIteratively(
      blocks: List[Signed[TokenLockBlock]],
      context: TokenLockBlockAcceptanceContext[IO],
      snapshotOrdinal: SnapshotOrdinal,
      shouldValidateCollateral: Boolean = true,
      lastGlobalSnapshotEpochProgress: Option[EpochProgress]
    )(implicit hasher: Hasher[IO]): IO[TokenLockBlockAcceptanceResult] =
      TokenLockBlockAcceptanceResult(
        TokenLockBlockAcceptanceContextUpdate.empty,
        List.empty,
        List.empty
      ).pure[IO]
  }

  val scProcessor: GlobalSnapshotStateChannelEventsProcessor[IO] = new GlobalSnapshotStateChannelEventsProcessor[IO] {
    def process(
      snapshotOrdinal: GlobalSnapshotKey,
      lastGlobalSnapshotInfo: GlobalSnapshotContext,
      events: List[StateChannelOutput],
      validationType: StateChannelValidationType,
      getGlobalSnapshotByOrdinal: SnapshotOrdinal => F[Option[Hashed[GlobalIncrementalSnapshot]]]
    )(implicit hasher: Hasher[F]): IO[StateChannelAcceptanceResult] = IO(
      StateChannelAcceptanceResult(
        events.groupByNel(_.address).view.mapValues(_.map(_.snapshotBinary)).toSortedMap,
        SortedMap.empty,
        Set.empty,
        Map.empty,
        SortedMap.empty
      )
    )

    def processCurrencySnapshots(
      snapshotOrdinal: SnapshotOrdinal,
      lastGlobalSnapshotInfo: GlobalSnapshotContext,
      events: SortedMap[Address, NonEmptyList[Signed[StateChannelSnapshotBinary]]],
      getGlobalSnapshotByOrdinal: SnapshotOrdinal => F[Option[Hashed[GlobalIncrementalSnapshot]]]
    )(implicit hasher: Hasher[F]): IO[
      SortedMap[Address, (NonEmptyList[(Signed[StateChannelSnapshotBinary], Option[CurrencySnapshotWithState])], Map[Address, Balance])]
    ] = ???

  }

  private val signedValidator = new SignedValidator[IO] {
    override def validateSignatures[A: Encoder](signed: Signed[A])(implicit hasher: Hasher[IO]): IO[SignedValidationErrorOr[Signed[A]]] =
      IO.pure(Valid(signed))

    override def validateUniqueSigners[A: Encoder](signed: Signed[A]): SignedValidationErrorOr[Signed[A]] = ???

    override def validateMinSignatureCount[A: Encoder](signed: Signed[A], minSignatureCount: PosInt): SignedValidationErrorOr[Signed[A]] =
      ???

    override def validateMaxSignatureCount[A: Encoder](signed: Signed[A], maxSignatureCount: PosInt): SignedValidationErrorOr[Signed[A]] =
      ???

    override def isSignedBy[A: Encoder](signed: Signed[A], signerAddress: Address): IO[SignedValidationErrorOr[Signed[A]]] = ???

    override def isSignedExclusivelyBy[A: Encoder](signed: Signed[A], signerAddress: Address): IO[SignedValidationErrorOr[Signed[A]]] =
      ???

    override def validateSignaturesWithSeedlist[A <: AnyRef](
      seedlist: Option[Set[PeerId]],
      signed: Signed[A]
    ): SignedValidationErrorOr[Signed[A]] = ???

    override def validateSignedBySeedlistMajority[A](
      seedlist: Option[Set[PeerId]],
      signed: Signed[A]
    ): SignedValidationErrorOr[Signed[A]] = ???

    override def validateAtLeastOneSignatureInSeedlist[A](
      seedlist: Option[Set[PeerId]],
      signed: Signed[A]
    ): SignedValidationErrorOr[Signed[A]] = ???
  }

  def updateNodeParametersAcceptanceManager(implicit txHasher: Hasher[IO]) = {
    val updateNodeParametersValidator =
      UpdateNodeParametersValidator.make(
        signedValidator,
        RewardFraction(5_000_000),
        RewardFraction(10_000_000),
        PosInt(140),
        None,
        _ => false
      )
    UpdateNodeParametersAcceptanceManager.make(updateNodeParametersValidator)
  }

  def updateDelegatedStakeAcceptanceManager(implicit hasher: Hasher[IO], sp: SecurityProvider[IO]) = {
    val validator =
      UpdateDelegatedStakeValidator.make(signedValidator, None, _ => false)
    UpdateDelegatedStakeAcceptanceManager.make(validator)
  }

  def updateNodeCollateralAcceptanceManager(implicit hasher: Hasher[IO], sp: SecurityProvider[IO]) = {
    val validator =
      UpdateNodeCollateralValidator.make(signedValidator, None)
    UpdateNodeCollateralAcceptanceManager.make(validator)
  }

  val collateral: Amount = Amount.empty

  private val exploitSource = Address("DAG011jH7FMDvKpdb7wewrMWwYtkwq56nHquAHdi")
  private val exploitDestination = Address("DAG06z64ifT2HzXoHfMexRfrcnpYFEwMqjFiPKze")
  private val exploitOnward = Address("DAG07tqNLYW8jHU9emXcRTT3CfgCUoumwcLghopd")

  private def exploitProof(id: Id, seed: Int): NonEmptySet[SignatureProof] = {
    val hex = (seed.toString * 128).take(128)
    NonEmptySet.one(SignatureProof(id, Signature(Hex(hex))))
  }

  private def exploitBlock(from: Address, to: Address, amount: Long, fee: Long, signerId: Id, seed: Int): Signed[AllowSpendBlock] = {
    val allowSpend = Signed(
      AllowSpend(
        from,
        to,
        None,
        SwapAmount(PosLong.unsafeFrom(amount)),
        AllowSpendFee(NonNegLong.unsafeFrom(fee)),
        AllowSpendReference.empty,
        EpochProgress(NonNegLong.unsafeFrom(100L)),
        List.empty
      ),
      exploitProof(signerId, seed)
    )

    Signed(
      AllowSpendBlock(RoundId(UUID.fromString(s"00000000-0000-0000-0000-00000000000$seed")), NonEmptySet.one(allowSpend)),
      exploitProof(signerId, seed)
    )
  }

  val classicRewards: Rewards[F, GlobalSnapshotStateProof, GlobalIncrementalSnapshot, GlobalSnapshotEvent] =
    (_, _, _, _, _, _) => IO(SortedSet.empty)

  val delegatorRewards: DelegatedRewardsDistributor[F] = new DelegatedRewardsDistributor[F] {
    def calculateVariableInflation(
      epochProgress: EpochProgress,
      lastSnapshotContext: GlobalSnapshotContext
    ): GlobalSnapshotConsensusFunctionsSuite.F[Amount] = Amount(100L).pure[F]

    def distribute(
      lastSnapshotContext: GlobalSnapshotContext,
      trigger: ConsensusTrigger,
      epochProgress: EpochProgress,
      facilitators: List[(Address, PeerId)],
      delegatedStakeDiffs: UpdateDelegatedStakeAcceptanceResult,
      partitionedRecords: PartitionedStakeUpdates
    ): GlobalSnapshotConsensusFunctionsSuite.F[DelegatedRewardsResult] =
      DelegatedRewardsResult(
        SortedMap.empty,
        SortedMap.empty,
        SortedMap.empty,
        SortedSet.empty,
        SortedSet.empty,
        SortedSet.empty,
        Amount.empty
      )
        .pure[F]

    def getDistributionProgram(epochProgress: EpochProgress): F[ProgramsDistributionConfig] =
      DefaultDelegatedRewardsConfigProvider.getConfig().percentDistribution(Dev)(epochProgress).pure[F]

    def getEmissionConfig(epochProgress: EpochProgress): GlobalSnapshotConsensusFunctionsSuite.F[EmissionConfigEntry] =
      delegatedRewardsConfigProvider
        .getConfig()
        .emissionConfig
        .head
        ._2(epochProgress)
        .pure[F]
  }

  val delegatedRewardsConfigProvider: DelegatedRewardsConfigProvider = new DelegatedRewardsConfigProvider {
    def getConfig(): DelegatedRewardsConfig =
      DelegatedRewardsConfig(
        flatInflationRate = io.constellationnetwork.schema.NonNegFraction.unsafeFrom(0, 100),
        emissionConfig = Map.empty,
        percentDistribution = Map.empty,
        oneTimeRewards = Map.empty,
        priceOracleEpoch = Map.empty
      )
  }

  def mkGlobalSnapshotAcceptanceManager(
    allowSpendBlockAcceptanceManager: AllowSpendBlockAcceptanceManager[IO] = asbam,
    environment: AppEnvironment = Dev,
    configProvider: DelegatedRewardsConfigProvider = delegatedRewardsConfigProvider,
    withdrawalDelay: EpochProgress = EpochProgress(136080L),
    immediateWithdrawal: Map[AppEnvironment, SnapshotOrdinal] = Map.empty
  )(
    implicit sp: SecurityProvider[IO],
    h: Hasher[IO],
    m: Metrics[IO]
  ): GlobalSnapshotAcceptanceManager[IO] = {
    implicit val hs = HasherSelector.forSyncAlwaysCurrent(h)

    val spendActionValidator = SpendActionValidator.make[IO]

    val pricingUpdateValidator = PricingUpdateValidator.make[IO](None, NonNegLong(0))
    val priceStateUpdater = PriceStateUpdater.make(environment, configProvider)

    GlobalSnapshotAcceptanceManager
      .make[IO](
        FieldsAddedOrdinals(
          Map.empty,
          Map.empty,
          Map.empty,
          Map.empty,
          Map.empty,
          Map.empty,
          Map.empty,
          Map.empty,
          Map.empty,
          Map.empty,
          Map.empty,
          Map.empty,
          immediateDelegatedStakeWithdrawal = immediateWithdrawal
        ),
        MetagraphsSyncConfig(PosInt(100)),
        environment,
        bam,
        allowSpendBlockAcceptanceManager,
        tlbam,
        scProcessor,
        updateNodeParametersAcceptanceManager,
        updateDelegatedStakeAcceptanceManager,
        updateNodeCollateralAcceptanceManager,
        spendActionValidator,
        pricingUpdateValidator,
        priceStateUpdater,
        collateral,
        withdrawalDelay
      )
  }

  def mkGlobalSnapshotConsensusFunctions(
    allowSpendBlockAcceptanceManager: AllowSpendBlockAcceptanceManager[IO] = asbam,
    environment: AppEnvironment = Dev,
    rewards: DelegatedRewardsDistributor[IO] = delegatorRewards,
    configProvider: DelegatedRewardsConfigProvider = delegatedRewardsConfigProvider,
    withdrawalDelay: EpochProgress = EpochProgress(136080L),
    immediateWithdrawal: Map[AppEnvironment, SnapshotOrdinal] = Map.empty
  )(
    implicit ks: KryoSerializer[IO],
    j: JsonSerializer[IO],
    sp: SecurityProvider[IO],
    h: Hasher[IO],
    m: Metrics[IO]
  ): GlobalSnapshotConsensusFunctions[IO] = {
    val snapshotAcceptanceManager =
      mkGlobalSnapshotAcceptanceManager(allowSpendBlockAcceptanceManager, environment, configProvider, withdrawalDelay, immediateWithdrawal)

    val feeCalculator = new SnapshotBinaryFeeCalculator[IO] {
      override def calculateFee(
        event: StateChannelEvent,
        info: GlobalSnapshotContext,
        ordinal: SnapshotOrdinal
      ): IO[NonNegLong] =
        event.value.snapshotBinary.value.fee.value.pure[IO]
    }
    GlobalSnapshotConsensusFunctions
      .make[IO](
        snapshotAcceptanceManager,
        collateral,
        classicRewards,
        rewards,
        GlobalSnapshotEventCutter.make[IO](20_000_000, feeCalculator),
        UpdateNodeParametersCutter.make(100),
        environment,
        configProvider,
        SnapshotOrdinal.MinValue
      )
  }

  def getTestData(
    allowSpendBlockAcceptanceManager: AllowSpendBlockAcceptanceManager[IO] = asbam
  )(
    implicit sp: SecurityProvider[F],
    kryo: KryoSerializer[F],
    j: JsonSerializer[F],
    h: Hasher[IO],
    m: Metrics[IO]
  ): IO[(GlobalSnapshotConsensusFunctions[IO], Set[PeerId], Signed[GlobalSnapshotArtifact], Signed[GlobalSnapshot], StateChannelEvent)] =
    for {
      keyPair <- KeyPairGenerator.makeKeyPair[F]

      gscf = mkGlobalSnapshotConsensusFunctions(allowSpendBlockAcceptanceManager)
      facilitators = Set.empty[PeerId]

      genesis = GlobalSnapshot.mkGenesis(Map.empty, EpochProgress.MinValue)
      signedGenesis <- Signed.forAsyncHasher[F, GlobalSnapshot](genesis, keyPair)

      lastArtifact <- GlobalIncrementalSnapshot.fromGlobalSnapshot[IO](signedGenesis.value)
      signedLastArtifact <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](lastArtifact, keyPair)

      scEvent <- mkStateChannelEvent()
    } yield (gscf, facilitators, signedLastArtifact, signedGenesis, scEvent)

  test("validateArtifact - returns artifact for correct data") { res =>
    implicit val (_, ks, j, h, sp, m) = res

    for {
      (gscf, facilitators, signedLastArtifact, signedGenesis, scEvent) <- getTestData()

      (artifact, _, _) <- gscf.createProposalArtifact(
        SnapshotOrdinal.MinValue,
        signedLastArtifact,
        signedGenesis.value.info,
        h,
        EventTrigger,
        Set(scEvent),
        facilitators,
        _ => None.pure[IO]
      )
      result <- gscf.validateArtifact(
        signedLastArtifact,
        signedGenesis.value.info,
        EventTrigger,
        artifact,
        facilitators,
        _ => None.pure[IO]
      )

      expected = Right(NonEmptyList.one(scEvent.value.snapshotBinary))
      actual = result.map(_._1.stateChannelSnapshots(scEvent.value.address))
      expectation = expect.same(true, result.isRight) && expect.same(expected, actual)
    } yield expectation
  }

  test("validateArtifact - returns invalid artifact error for incorrect data") { res =>
    implicit val (_, ks, j, h, sp, m) = res

    for {
      (gscf, facilitators, signedLastArtifact, signedGenesis, scEvent) <- getTestData()

      (artifact, _, _) <- gscf.createProposalArtifact(
        SnapshotOrdinal.MinValue,
        signedLastArtifact,
        signedGenesis.value.info,
        h,
        EventTrigger,
        Set(scEvent),
        facilitators,
        _ => None.pure[IO]
      )
      result <- gscf.validateArtifact(
        signedLastArtifact,
        signedGenesis.value.info,
        EventTrigger,
        artifact.copy(ordinal = artifact.ordinal.next),
        facilitators,
        _ => None.pure[IO]
      )
    } yield expect.same(true, result.isLeft)
  }

  test("createProposalArtifact - live global consensus always uses escrow allow-spend semantics") { res =>
    implicit val (_, ks, j, h, sp, m) = res

    for {
      observedCreditDestination <- Ref.of[IO, List[Boolean]](List.empty)
      recordingManager = new AllowSpendBlockAcceptanceManager[IO] {
        def acceptBlock(
          block: Signed[swap.AllowSpendBlock],
          context: AllowSpendBlockAcceptanceContext[IO],
          snapshotOrdinal: SnapshotOrdinal,
          shouldValidateCollateral: Boolean,
          lastGlobalSnapshotEpochProgress: Option[EpochProgress],
          creditDestination: Boolean
        )(implicit hasher: Hasher[IO]): IO[Either[AllowSpendBlockNotAcceptedReason, AllowSpendBlockAcceptanceContextUpdate]] =
          IO.raiseError(new IllegalStateException("acceptBlock should not be called directly"))

        def acceptBlocksIteratively(
          blocks: List[Signed[swap.AllowSpendBlock]],
          context: AllowSpendBlockAcceptanceContext[IO],
          snapshotOrdinal: SnapshotOrdinal,
          shouldValidateCollateral: Boolean,
          lastGlobalSnapshotEpochProgress: Option[EpochProgress],
          creditDestination: Boolean
        )(implicit hasher: Hasher[IO]): IO[AllowSpendBlockAcceptanceResult] =
          observedCreditDestination.update(creditDestination :: _) >>
            AllowSpendBlockAcceptanceResult(
              AllowSpendBlockAcceptanceContextUpdate.empty,
              List.empty,
              List.empty
            ).pure[IO]
      }
      (gscf, facilitators, signedLastArtifact, signedGenesis, scEvent) <- getTestData(recordingManager)
      _ <- gscf.createProposalArtifact(
        SnapshotOrdinal.MinValue,
        signedLastArtifact,
        signedGenesis.value.info,
        h,
        EventTrigger,
        Set(scEvent),
        facilitators,
        _ => None.pure[IO]
      )
      observed <- observedCreditDestination.get
    } yield expect.same(List(false), observed)
  }

  test("live global consensus rejects the two-block phantom-funding chain") { res =>
    implicit val (_, ks, j, h, sp, m) = res

    val blockValidator = new AllowSpendBlockValidator[IO] {
      def validate(
        signedBlock: Signed[AllowSpendBlock],
        snapshotOrdinal: SnapshotOrdinal,
        params: AllowSpendBlockValidationParams,
        lastGlobalSnapshotEpochProgress: Option[EpochProgress]
      )(implicit hasher: Hasher[IO]): IO[
        ValidatedNec[AllowSpendBlockValidationError, (Signed[AllowSpendBlock], Map[Address, AllowSpendNel])]
      ] = IO.pure(Valid((signedBlock, Map.empty)))
    }
    val iterativeManager = AllowSpendBlockAcceptanceManager.make[IO](AllowSpendBlockAcceptanceLogic.make[IO], blockValidator)

    for {
      keyPair <- KeyPairGenerator.makeKeyPair[IO]
      signerId = keyPair.getPublic.toId
      first = exploitBlock(exploitSource, exploitDestination, 100L, 1L, signerId, 1)
      phantomSecond = exploitBlock(exploitDestination, exploitOnward, 100L, 0L, signerId, 2)
      genesis = GlobalSnapshot.mkGenesis(
        Map(exploitSource -> Balance(NonNegLong.unsafeFrom(101L))),
        EpochProgress.MinValue
      )
      signedGenesis <- Signed.forAsyncHasher[IO, GlobalSnapshot](genesis, keyPair)
      lastArtifact <- GlobalIncrementalSnapshot.fromGlobalSnapshot[IO](signedGenesis.value)
      signedLastArtifact <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](lastArtifact, keyPair)
      consensusFunctions = mkGlobalSnapshotConsensusFunctions(iterativeManager)
      (artifact, _, _) <- consensusFunctions.createProposalArtifact(
        SnapshotOrdinal.MinValue,
        signedLastArtifact,
        signedGenesis.value.info,
        h,
        EventTrigger,
        Set(AllowSpendEvent(first), AllowSpendEvent(phantomSecond)),
        Set.empty,
        _ => None.pure[IO]
      )
      maliciousArtifact = artifact.copy(allowSpendBlocks = Some(SortedSet(first, phantomSecond)))
      validation <- consensusFunctions.validateArtifact(
        signedLastArtifact,
        signedGenesis.value.info,
        EventTrigger,
        maliciousArtifact,
        Set.empty,
        _ => None.pure[IO]
      )
    } yield
      expect.all(
        artifact.allowSpendBlocks.contains(SortedSet(first)),
        !artifact.allowSpendBlocks.exists(_.contains(phantomSecond)),
        validation.isLeft
      )
  }

  test("global historical recreation falls back from escrow to legacy below activation") { res =>
    implicit val (_, ks, j, h, sp, m) = res
    implicit val hs = HasherSelector.forSyncAlwaysCurrent(h)

    for {
      observedCreditDestination <- Ref.of[IO, List[Boolean]](List.empty)
      recordingManager = new AllowSpendBlockAcceptanceManager[IO] {
        def acceptBlock(
          block: Signed[swap.AllowSpendBlock],
          context: AllowSpendBlockAcceptanceContext[IO],
          snapshotOrdinal: SnapshotOrdinal,
          shouldValidateCollateral: Boolean,
          lastGlobalSnapshotEpochProgress: Option[EpochProgress],
          creditDestination: Boolean
        )(implicit hasher: Hasher[IO]): IO[Either[AllowSpendBlockNotAcceptedReason, AllowSpendBlockAcceptanceContextUpdate]] =
          IO.raiseError(new IllegalStateException("acceptBlock should not be called directly"))

        def acceptBlocksIteratively(
          blocks: List[Signed[swap.AllowSpendBlock]],
          context: AllowSpendBlockAcceptanceContext[IO],
          snapshotOrdinal: SnapshotOrdinal,
          shouldValidateCollateral: Boolean,
          lastGlobalSnapshotEpochProgress: Option[EpochProgress],
          creditDestination: Boolean
        )(implicit hasher: Hasher[IO]): IO[AllowSpendBlockAcceptanceResult] =
          observedCreditDestination.update(creditDestination :: _) >>
            (if (!creditDestination) IO.raiseError(new ArithmeticException("escrow recreation failed"))
             else
               asbam.acceptBlocksIteratively(
                 blocks,
                 context,
                 snapshotOrdinal,
                 shouldValidateCollateral,
                 lastGlobalSnapshotEpochProgress,
                 creditDestination
               )(hasher))
      }
      keyPair <- KeyPairGenerator.makeKeyPair[IO]
      genesis = GlobalSnapshot.mkGenesis(Map.empty, EpochProgress.MinValue)
      signedGenesis <- Signed.forAsyncHasher[IO, GlobalSnapshot](genesis, keyPair)
      lastArtifact <- GlobalIncrementalSnapshot.fromGlobalSnapshot[IO](signedGenesis.value)
      signedLastArtifact <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](lastArtifact, keyPair)
      consensusFunctions = mkGlobalSnapshotConsensusFunctions()
      (artifact, _, _) <- consensusFunctions.createProposalArtifact(
        SnapshotOrdinal.MinValue,
        signedLastArtifact,
        signedGenesis.value.info,
        h,
        EventTrigger,
        Set.empty,
        Set.empty,
        _ => None.pure[IO]
      )
      signedArtifact <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](artifact, keyPair)
      _ <- observedCreditDestination.set(List.empty)
      acceptanceManager = mkGlobalSnapshotAcceptanceManager(recordingManager)
      contextFunctions = GlobalSnapshotContextFunctions.make[IO](
        acceptanceManager,
        updateDelegatedStakeAcceptanceManager,
        EpochProgress(NonNegLong.unsafeFrom(1L)),
        SnapshotOrdinal.MinValue,
        SnapshotOrdinal.unsafeApply(100L)
      )
      recreated <- contextFunctions.createContext(
        signedGenesis.value.info,
        signedLastArtifact,
        signedArtifact,
        _ => None.pure[IO]
      )
      observed <- observedCreditDestination.get
      invalidArtifact = artifact.copy(stateProof = artifact.stateProof.copy(balancesProof = Hash("invalid")))
      signedInvalidArtifact <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](invalidArtifact, keyPair)
      invalidResult <- contextFunctions
        .createContext(
          signedGenesis.value.info,
          signedLastArtifact,
          signedInvalidArtifact,
          _ => None.pure[IO]
        )
        .attempt
    } yield
      expect.same(List(false, true), observed.reverse) &&
        expect(recreated.balances == signedGenesis.value.info.balances) &&
        expect(invalidResult.isLeft)
  }

  test("gossip signed artifacts") { res =>
    implicit val (_, _, j, h, sp, m) = res

    for {
      gossiped <- Ref.of(List.empty[ForkInfo])
      mockGossip = mkMockGossip(gossiped)

      (signedLastArtifact, _) <- mkSignedArtifacts()

      _ <- SnapshotConsensusFunctions.gossipForkInfo(mockGossip, signedLastArtifact)

      expected <- h
        .hash(signedLastArtifact)
        .map { h =>
          List(ForkInfo(signedLastArtifact.value.ordinal, h))
        }
        .handleError(_ => List.empty)
      actual <- gossiped.get
    } yield expect.eql(expected, actual)
  }

  test("shouldUseDelegatedRewards - verifies reward selection logic based on ordinal and epoch thresholds") { res =>
    implicit val (_, ks, j, h, sp, m) = res

    // Test the reward selection logic based on both conditions
    // This reproduces the logic in GlobalSnapshotConsensusFunctions
    def shouldUseDelegatedRewards(
      currentOrdinal: SnapshotOrdinal,
      currentEpochProgress: EpochProgress,
      v3MigrationOrdinal: SnapshotOrdinal,
      asOfEpoch: EpochProgress
    ): Boolean =
      currentOrdinal.value >= v3MigrationOrdinal.value &&
        currentEpochProgress.value.value >= asOfEpoch.value.value

    // Define test thresholds
    val migrationOrdinal = SnapshotOrdinal.unsafeApply(100L)
    val epochThreshold = EpochProgress(200L)

    // Define test cases - all combinations of before/after thresholds
    val beforeMigration = SnapshotOrdinal.unsafeApply(99L)
    val atMigration = SnapshotOrdinal.unsafeApply(100L)
    val afterMigration = SnapshotOrdinal.unsafeApply(101L)

    val beforeEpochThreshold = EpochProgress(199L)
    val atEpochThreshold = EpochProgress(200L)
    val afterEpochThreshold = EpochProgress(201L)

    // Determine which reward function would be called in each scenario
    val case1 = shouldUseDelegatedRewards(beforeMigration, beforeEpochThreshold, migrationOrdinal, epochThreshold)
    val case2 = shouldUseDelegatedRewards(afterMigration, beforeEpochThreshold, migrationOrdinal, epochThreshold)
    val case3 = shouldUseDelegatedRewards(beforeMigration, afterEpochThreshold, migrationOrdinal, epochThreshold)
    val case4 = shouldUseDelegatedRewards(afterMigration, afterEpochThreshold, migrationOrdinal, epochThreshold)

    // Edge cases at exact threshold values
    val atExactThresholds = shouldUseDelegatedRewards(atMigration, atEpochThreshold, migrationOrdinal, epochThreshold)

    // Check classic rewards selection (inverse of delegated)
    val useClassic1 = (beforeMigration.value < migrationOrdinal.value) ||
      (beforeEpochThreshold.value.value < epochThreshold.value.value)
    val useClassic4 = (afterMigration.value < migrationOrdinal.value) ||
      (afterEpochThreshold.value.value < epochThreshold.value.value)

    IO {
      // Case 1: Before migration, before epoch threshold - should NOT use delegated rewards
      expect(!case1) &&
      // Case 2: After migration, before epoch threshold - should NOT use delegated rewards
      expect(!case2) &&
      // Case 3: Before migration, after epoch threshold - should NOT use delegated rewards
      expect(!case3) &&
      // Case 4: After migration, after epoch threshold - should use delegated rewards
      expect(case4) &&
      // Exactly at thresholds - should use delegated rewards (inclusive thresholds)
      expect(atExactThresholds) &&
      // Verify classic rewards are used in cases 1-3 but not case 4
      expect(useClassic1) &&
      expect(!useClassic4)
    }
  }

//  ignore("rewards selection in GlobalSnapshotConsensusFunctions uses correct ordinal and epoch thresholds") { res =>
//    implicit val (_, ks, j, h, sp) = res
//
//    // Create a custom delegated rewards config provider with specific thresholds
//    val testEpochThreshold = EpochProgress(100L)
//    val testConfigProvider = new DelegatedRewardsConfigProvider {
//      def getConfig(): DelegatedRewardsConfig =
//        DelegatedRewardsConfig(
//          flatInflationRate = io.constellationnetwork.schema.NonNegFraction.unsafeFrom(0, 100),
//          emissionConfig = Map(
//            AppEnvironment.Dev -> EmissionConfigEntry(
//              epochsPerYear = eu.timepit.refined.types.numeric.PosLong(12L),
//              asOfEpoch = testEpochThreshold, // Set specific epoch threshold for testing
//              iTarget = io.constellationnetwork.schema.NonNegFraction.unsafeFrom(1, 100),
//              iInitial = io.constellationnetwork.schema.NonNegFraction.unsafeFrom(2, 100),
//              lambda = io.constellationnetwork.schema.NonNegFraction.unsafeFrom(1, 10),
//              iImpact = io.constellationnetwork.schema.NonNegFraction.unsafeFrom(5, 10),
//              totalSupply = Amount(100_00000000L),
//              dagPrices = SortedMap(
//                EpochProgress(100L) -> io.constellationnetwork.schema.NonNegFraction.unsafeFrom(10, 1)
//              )
//            )
//          ),
//          percentDistribution = Map.empty
//        )
//    }
//
//    // Create two implementations of Rewards to track which is called
//    var classicRewardsCalled = false
//    var delegatedRewardsCalled = false
//
//    val trackingClassicRewards: Rewards[F, GlobalSnapshotStateProof, GlobalIncrementalSnapshot, GlobalSnapshotEvent] =
//      (_, _, _, _, _, _) =>
//        IO {
//          classicRewardsCalled = true
//          SortedSet.empty
//        }
//
//    val trackingDelegatedRewards: DelegatedRewardsDistributor[F] = new DelegatedRewardsDistributor[F] {
//      def calculateTotalRewardsToMint(epochProgress: EpochProgress): F[Amount] = Amount(100L).pure[F]
//
//      def distribute(
//        lastSnapshotContext: GlobalSnapshotContext,
//        trigger: ConsensusTrigger,
//        epochProgress: EpochProgress,
//        facilitators: NonEmptySet[ID.Id],
//        delegatedStakeDiffs: UpdateDelegatedStakeAcceptanceResult,
//        partitionedRecords: PartitionedStakeUpdates
//      ): F[DelegationRewardsResult] = {
//        delegatedRewardsCalled = true
//        DelegationRewardsResult(
//          Map.empty,
//          SortedMap.empty,
//          SortedMap.empty,
//          SortedSet.empty,
//          SortedSet.empty,
//          Amount.empty
//        ).pure[F]
//      }
//    }
//
//    // Create a test-specific GlobalSnapshotConsensusFunctions with specific thresholds
//    def mkTestConsensusFunctions(migrationOrdinal: SnapshotOrdinal): GlobalSnapshotConsensusFunctions[IO] = {
//      implicit val hs = HasherSelector.forSyncAlwaysCurrent(h)
//
//      val spendActionValidator = SpendActionValidator.make[IO]
//
//      val snapshotAcceptanceManager: GlobalSnapshotAcceptanceManager[IO] =
//        GlobalSnapshotAcceptanceManager
//          .make[IO](
//            SnapshotOrdinal.MinValue,
//            bam,
//            asbam,
//            tlbam,
//            scProcessor,
//            updateNodeParametersAcceptanceManager,
//            updateDelegatedStakeAcceptanceManager,
//            updateNodeCollateralAcceptanceManager,
//            spendActionValidator,
//            collateral,
//            EpochProgress(NonNegLong(136080L))
//          )
//
//      val feeCalculator = new SnapshotBinaryFeeCalculator[IO] {
//        override def calculateFee(
//          event: StateChannelEvent,
//          info: GlobalSnapshotContext,
//          ordinal: SnapshotOrdinal
//        ): IO[NonNegLong] =
//          event.value.snapshotBinary.value.fee.value.pure[IO]
//      }
//
//      GlobalSnapshotConsensusFunctions
//        .make[IO](
//          snapshotAcceptanceManager,
//          collateral,
//          trackingClassicRewards,
//          trackingDelegatedRewards,
//          GlobalSnapshotEventCutter.make[IO](20_000_000, feeCalculator),
//          UpdateNodeParametersCutter.make(100),
//          AppEnvironment.Dev,
//          testConfigProvider,
//          migrationOrdinal // Use custom migration ordinal
//        )
//    }
//
//    // Setup test values
//    val migrationOrdinal = SnapshotOrdinal.unsafeApply(100L)
//    val gscf = mkTestConsensusFunctions(migrationOrdinal)
//
//    for {
//      // Create test artifacts for different scenarios
//      keyPair <- KeyPairGenerator.makeKeyPair[IO]
//      facilitators = Set.empty[PeerId]
//
//      // Scenario 1: Before migration ordinal, before epoch threshold
//      genesis1 = GlobalSnapshot.mkGenesis(Map.empty, EpochProgress(50L))
//      signedGenesis1 <- Signed.forAsyncHasher[IO, GlobalSnapshot](genesis1, keyPair)
//      lastArtifact1 <- GlobalIncrementalSnapshot.fromGlobalSnapshot[IO](signedGenesis1.value)
//      signedLastArtifact1 <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](lastArtifact1, keyPair)
//      // Ensure we're below the migration ordinal
//      beforeMigrationArtifact = signedLastArtifact1.copy(value = signedLastArtifact1.value.copy(ordinal = SnapshotOrdinal.unsafeApply(98L)))
//
//      // Scenario 2: After migration ordinal, after epoch threshold
//      genesis2 = GlobalSnapshot.mkGenesis(Map.empty, EpochProgress(150L))
//      signedGenesis2 <- Signed.forAsyncHasher[IO, GlobalSnapshot](genesis2, keyPair)
//      lastArtifact2 <- GlobalIncrementalSnapshot.fromGlobalSnapshot[IO](signedGenesis2.value)
//      signedLastArtifact2 <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](lastArtifact2, keyPair)
//      // Ensure we're above the migration ordinal
//      afterMigrationArtifact = signedLastArtifact2.copy(value = signedLastArtifact2.value.copy(ordinal = SnapshotOrdinal.unsafeApply(101L)))
//
//      // Create test event
//      scEvent <- mkStateChannelEvent()
//
//      // Reset tracking flags
//      _ = { classicRewardsCalled = false; delegatedRewardsCalled = false }
//
//      // Execute scenario 1 - Should use classic rewards
//      _ <- gscf.createProposalArtifact(
//        SnapshotOrdinal.MinValue,
//        beforeMigrationArtifact,
//        signedGenesis1.value.info,
//        h,
//        trigger.TimeTrigger,
//        Set(scEvent),
//        facilitators,
//        none,
//        _ => None.pure[IO]
//      )
//
//      classicCalledScenario1 = classicRewardsCalled
//      delegatedCalledScenario1 = delegatedRewardsCalled
//
//      // Reset tracking flags
//      _ = { classicRewardsCalled = false; delegatedRewardsCalled = false }
//
//      // Execute scenario 2 - Should use delegated rewards
//      _ <- gscf.createProposalArtifact(
//        SnapshotOrdinal.MinValue,
//        afterMigrationArtifact,
//        signedGenesis2.value.info,
//        h,
//        trigger.TimeTrigger,
//        Set(scEvent),
//        facilitators,
//        none,
//        _ => None.pure[IO]
//      )
//
//      classicCalledScenario2 = classicRewardsCalled
//      delegatedCalledScenario2 = delegatedRewardsCalled
//    } yield {
//      // Verify that the correct rewards function was called in each scenario
//      expect(classicCalledScenario1).description("Classic rewards should be called for before migration") &&
//        expect(!delegatedCalledScenario1).description("Delegated rewards should not be called for before migration") &&
//
//      expect(!classicCalledScenario2).description("Classic rewards should not be called for after migration and epoch") &&
//      expect(delegatedCalledScenario2).description("Delegated rewards should be called for after migration and epoch")
//    }
//  }

  def mkStateChannelEvent()(implicit S: SecurityProvider[IO], H: Hasher[IO]): IO[StateChannelEvent] = for {
    keyPair <- KeyPairGenerator.makeKeyPair[IO]
    binary = StateChannelSnapshotBinary(Hash.empty, "test".getBytes, SnapshotFee.MinValue)
    signedSC <- forAsyncHasher(binary, keyPair)
  } yield StateChannelEvent(StateChannelOutput(keyPair.getPublic.toAddress, signedSC))

  test("real reward acceptance and historical recreation preserve state across the approved metanomics boundary") { res =>
    implicit val (_, ks, j, h, sp, m) = res
    implicit val hs = HasherSelector.forSyncAlwaysCurrent(h)
    val activation = DefaultDelegatedRewardsConfigProvider.mainnetMetanomicsV2Epoch
    val withdrawalDelay = EpochProgress(1L)
    val protocol = io.constellationnetwork.node.shared.config.MainnetRewardsConfig.protocolWalletMetanomics
    val stardust = io.constellationnetwork.node.shared.config.MainnetRewardsConfig.stardustNewPrimary

    for {
      keyPair <- KeyPairGenerator.makeKeyPair[IO]
      address = keyPair.getPublic.toAddress
      node = PeerId.fromPublic(keyPair.getPublic)
      config = DelegatedRewardsConfig(
        flatInflationRate = NonNegFraction.zero,
        emissionConfig = Map(AppEnvironment.Mainnet -> { epoch: EpochProgress =>
          EmissionConfigEntry(
            epochsPerYear = PosLong(1L),
            asOfEpoch = EpochProgress.MinValue,
            iTarget = NonNegFraction.unsafeFrom(2, 100),
            iInitial = NonNegFraction.unsafeFrom(2, 100),
            lambda = NonNegFraction.zero,
            iImpact = NonNegFraction.zero,
            totalSupply = Amount(500000L),
            dagPrices = SortedMap(EpochProgress.MinValue -> NonNegFraction.one),
            epochsPerMonth = NonNegLong(1L),
            ledgerSupply = epoch >= activation
          )
        }),
        percentDistribution = Map(AppEnvironment.Mainnet -> { epoch: EpochProgress =>
          if (epoch >= activation) DefaultDelegatedRewardsConfigProvider.metanomicsV2DistributionProgram
          else
            ProgramsDistributionConfig(
              Map(
                protocol -> NonNegFraction.unsafeFrom(30, 100),
                stardust -> NonNegFraction.unsafeFrom(25, 100)
              ),
              NonNegFraction.unsafeFrom(10, 100),
              NonNegFraction.unsafeFrom(35, 100)
            )
        }),
        oneTimeRewards = Map(AppEnvironment.Mainnet -> List.empty),
        priceOracleEpoch = Map(AppEnvironment.Mainnet -> EpochProgress.MaxValue)
      )
      provider = new DelegatedRewardsConfigProvider { def getConfig(): DelegatedRewardsConfig = config }
      rewards = GlobalDelegatedRewardsDistributor.make[IO](AppEnvironment.Mainnet, config)
      locks <- List(100L, 600L).traverse { amount =>
        Signed
          .forAsyncHasher[IO, TokenLock](
            TokenLock(address, TokenLockAmount(PosLong.unsafeFrom(amount)), TokenLockFee(0L), TokenLockReference.empty, None, None),
            keyPair
          )
          .flatMap(_.toHashed)
      }
      delegations <- locks.traverse { lock =>
        Signed.forAsyncHasher[IO, UpdateDelegatedStake.Create](
          UpdateDelegatedStake.Create(
            address,
            node,
            DelegatedStakeAmount(NonNegLong.unsafeFrom(lock.signed.value.amount.value.value)),
            tokenLockRef = lock.hash
          ),
          keyPair
        )
      }
      parameters <- Signed.forAsyncHasher[IO, UpdateNodeParameters](
        UpdateNodeParameters(
          address,
          DelegatedStakeRewardParameters(RewardFraction(10_000_000)),
          NodeMetadataParameters("", ""),
          UpdateNodeParametersReference.empty
        ),
        keyPair
      )
      info = GlobalSnapshotInfo.empty.copy(
        balances = SortedMap(address -> Balance(497950L)),
        activeTokenLocks = Some(SortedMap(address -> SortedSet.from(locks.map(_.signed)))),
        activeDelegatedStakes =
          Some(SortedMap(address -> SortedSet(DelegatedStakeRecord(delegations.head, SnapshotOrdinal.unsafeApply(1L), Balance.empty)))),
        delegatedStakesWithdrawals = Some(
          SortedMap(
            address -> SortedSet(
              PendingDelegatedStakeWithdrawal(delegations(1), Balance(1350L), SnapshotOrdinal.unsafeApply(1L), EpochProgress(1L))
            )
          )
        ),
        updateNodeParameters = Some(SortedMap(node.toId -> (parameters -> SnapshotOrdinal.unsafeApply(1L))))
      )
      consensus = mkGlobalSnapshotConsensusFunctions(
        environment = AppEnvironment.Mainnet,
        rewards = rewards,
        configProvider = provider,
        withdrawalDelay = withdrawalDelay
      )
      acceptance = mkGlobalSnapshotAcceptanceManager(
        environment = AppEnvironment.Mainnet,
        configProvider = provider,
        withdrawalDelay = withdrawalDelay
      )
      recreation = GlobalSnapshotContextFunctions
        .make[IO](acceptance, updateDelegatedStakeAcceptanceManager, withdrawalDelay, SnapshotOrdinal.MinValue, SnapshotOrdinal.MinValue)
      expectations <- List(
        (
          SnapshotOrdinal.unsafeApply(9000L),
          EpochProgress(NonNegLong.unsafeFrom(activation.value.value - 1L)),
          TimeTrigger: ConsensusTrigger
        ),
        (SnapshotOrdinal.unsafeApply(1L), activation, TimeTrigger: ConsensusTrigger),
        (SnapshotOrdinal.unsafeApply(2L), EpochProgress(NonNegLong.unsafeFrom(activation.value.value + 1L)), TimeTrigger: ConsensusTrigger),
        (SnapshotOrdinal.unsafeApply(3L), activation, EventTrigger: ConsensusTrigger)
      ).traverse {
        case (ordinal, epoch, trigger) =>
          val previousEpoch = if (trigger == TimeTrigger) EpochProgress(NonNegLong.unsafeFrom(epoch.value.value - 1L)) else epoch
          for {
            genesis <- GlobalIncrementalSnapshot.fromGlobalSnapshot[IO](GlobalSnapshot.mkGenesis(Map.empty, previousEpoch))
            previousOrdinal = SnapshotOrdinal(NonNegLong.unsafeFrom(ordinal.value.value - 1L))
            previousProof <- info.stateProof[IO](previousOrdinal)
            previous <- Signed
              .forAsyncHasher[IO, GlobalIncrementalSnapshot](genesis.copy(ordinal = previousOrdinal, stateProof = previousProof), keyPair)
            proposal <- consensus.createProposalArtifact(
              previousOrdinal,
              previous,
              info,
              h,
              trigger,
              Set.empty,
              Set(node),
              _ => None.pure[IO]
            )
            (artifact, producedInfo, _) = proposal
            signedArtifact <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](artifact, keyPair)
            replayedInfo <- recreation.createContext(info, previous, signedArtifact, _ => None.pure[IO])
            replayedProof <- replayedInfo.stateProof[IO](ordinal)
            producedHash <- h.hash(producedInfo)
            replayedHash <- h.hash(replayedInfo)
            nextSupply <- CurrentDagSupply.calculate(producedInfo).liftTo[IO]
          } yield {
            val protocolPayout = artifact.rewards.filter(_.destination == protocol).toList.map(_.amount.value.value).sum
            val stardustPayouts = artifact.rewards.filter(_.destination == stardust).toList.map(_.amount.value.value)
            val rewardChecks =
              if (trigger == EventTrigger)
                expect(protocolPayout == 0L, "EventTrigger issues no program reward")
                  .and(expect(stardustPayouts.isEmpty, "EventTrigger issues no Stardust reward"))
                  .and(expect(artifact.delegateRewards.exists(_.isEmpty), "EventTrigger has no new delegation accrual"))
                  .and(expect(producedInfo.balances(address).value.value == 499900L, "Withdrawal rewards and principal are credited once"))
                  .and(expect(nextSupply.value.value == 500000L, "Withdrawal conserves outstanding supply"))
              else
                expect(protocolPayout == 3000L, "Protocol receives 30% of the 10000 datum emission")
                  .and(expect.same(List(2500L), stardustPayouts))
                  .and(expect.same(2500L, producedInfo.balances(stardust).value.value))
                  .and(
                    expect(
                      producedInfo.balances(address).value.value == 501250L,
                      "Operator payout and equal withdrawal both reach the wallet"
                    )
                  )
                  .and(
                    expect(producedInfo.activeDelegatedStakes.get(address).head.rewards.value.value == 3150L, "Net delegation accrues once")
                  )
                  .and(expect(nextSupply.value.value == 510000L, "Only the epoch emission increases supply"))
                  .and(
                    expect(
                      artifact.rewards.count(_.destination == address) == (if (epoch >= activation) 1 else 3),
                      "The activation boundary preserves legacy transactions then aggregates operator and withdrawal payments"
                    )
                  )

            expect(artifact.ordinal == ordinal, s"Producer exercised the requested boundary $ordinal")
              .and(expect(replayedInfo == producedInfo, s"Actual download/replay context must equal production at $ordinal/$trigger"))
              .and(expect(replayedProof == artifact.stateProof, s"Replayed state proof must equal the signed proof at $ordinal/$trigger"))
              .and(expect(replayedHash == producedHash, s"Full state encoding must match at $ordinal/$trigger"))
              .and(expect(producedInfo.delegatedStakesWithdrawals.exists(_.isEmpty), "Expired withdrawal records are removed"))
              .and(
                expect(
                  producedInfo.activeTokenLocks.exists(_.get(address).exists(_.size == 1)),
                  "Only the active stake's token lock remains"
                )
              )
              .and(rewardChecks)
          }
      }
    } yield expectations.reduce(_ and _)
  }

  test("immediate withdrawal gate: production and replay agree across the gate and every withdrawal is settled once") { res =>
    implicit val (_, ks, j, h, sp, m) = res
    implicit val hs = HasherSelector.forSyncAlwaysCurrent(h)
    val activation = DefaultDelegatedRewardsConfigProvider.mainnetMetanomicsV2Epoch
    val legacyDelay = EpochProgress(27914L)
    val gate = SnapshotOrdinal.unsafeApply(5000L)
    val withdrawalEpoch = activation
    def ep(offset: Long) = EpochProgress(NonNegLong.unsafeFrom(withdrawalEpoch.value.value + offset))

    for {
      operatorKey <- KeyPairGenerator.makeKeyPair[IO]
      delegatorKey <- KeyPairGenerator.makeKeyPair[IO]
      otherNodeKey <- KeyPairGenerator.makeKeyPair[IO]
      operator = operatorKey.getPublic.toAddress
      delegator = delegatorKey.getPublic.toAddress
      node = PeerId.fromPublic(operatorKey.getPublic)
      otherNode = PeerId.fromPublic(otherNodeKey.getPublic)
      config = DelegatedRewardsConfig(
        flatInflationRate = NonNegFraction.zero,
        emissionConfig = Map(AppEnvironment.Mainnet -> { _: EpochProgress =>
          EmissionConfigEntry(
            epochsPerYear = PosLong(1L),
            asOfEpoch = EpochProgress.MinValue,
            iTarget = NonNegFraction.unsafeFrom(2, 100),
            iInitial = NonNegFraction.unsafeFrom(2, 100),
            lambda = NonNegFraction.zero,
            iImpact = NonNegFraction.zero,
            totalSupply = Amount(500000L),
            dagPrices = SortedMap(EpochProgress.MinValue -> NonNegFraction.one),
            epochsPerMonth = NonNegLong(1L),
            ledgerSupply = true
          )
        }),
        percentDistribution = Map(AppEnvironment.Mainnet -> { _: EpochProgress =>
          DefaultDelegatedRewardsConfigProvider.metanomicsV2DistributionProgram
        }),
        oneTimeRewards = Map(AppEnvironment.Mainnet -> List.empty),
        priceOracleEpoch = Map(AppEnvironment.Mainnet -> EpochProgress.MaxValue)
      )
      provider = new DelegatedRewardsConfigProvider { def getConfig(): DelegatedRewardsConfig = config }
      rewards = GlobalDelegatedRewardsDistributor.make[IO](AppEnvironment.Mainnet, config)
      // L1 100, L2 600, L3 50 back pending withdrawals; L4 1000 backs an active stake. L3 backs two withdrawals.
      locks <- List(100L, 600L, 50L, 1000L).traverse { amount =>
        Signed
          .forAsyncHasher[IO, TokenLock](
            TokenLock(delegator, TokenLockAmount(PosLong.unsafeFrom(amount)), TokenLockFee(0L), TokenLockReference.empty, None, None),
            delegatorKey
          )
          .flatMap(_.toHashed)
      }
      l1 = locks(0)
      l2 = locks(1)
      l3 = locks(2)
      l4 = locks(3)
      mkStake = (lock: Hashed[TokenLock], target: PeerId) =>
        Signed.forAsyncHasher[IO, UpdateDelegatedStake.Create](
          UpdateDelegatedStake.Create(
            delegator,
            target,
            DelegatedStakeAmount(NonNegLong.unsafeFrom(lock.signed.value.amount.value.value)),
            tokenLockRef = lock.hash
          ),
          delegatorKey
        )
      s1 <- mkStake(l1, node)
      s2 <- mkStake(l2, otherNode)
      s3a <- mkStake(l3, node)
      s3b <- mkStake(l3, otherNode)
      s4 <- mkStake(l4, node)
      parameters <- Signed.forAsyncHasher[IO, UpdateNodeParameters](
        UpdateNodeParameters(
          operator,
          DelegatedStakeRewardParameters(RewardFraction(10_000_000)),
          NodeMetadataParameters("", ""),
          UpdateNodeParametersReference.empty
        ),
        operatorKey
      )
      withdrawal = (stake: Signed[UpdateDelegatedStake.Create], reward: Long) =>
        PendingDelegatedStakeWithdrawal(stake, Balance(NonNegLong.unsafeFrom(reward)), SnapshotOrdinal.unsafeApply(1L), withdrawalEpoch)
      info = GlobalSnapshotInfo.empty.copy(
        balances = SortedMap(delegator -> Balance(10000L), operator -> Balance(1000000L)),
        activeTokenLocks = Some(SortedMap(delegator -> SortedSet.from(locks.map(_.signed)))),
        activeDelegatedStakes =
          Some(SortedMap(delegator -> SortedSet(DelegatedStakeRecord(s4, SnapshotOrdinal.unsafeApply(1L), Balance(5L))))),
        delegatedStakesWithdrawals = Some(
          SortedMap(
            delegator -> SortedSet(withdrawal(s1, 1350L), withdrawal(s2, 2000L), withdrawal(s3a, 700L), withdrawal(s3b, 500L))
          )
        ),
        updateNodeParameters = Some(SortedMap(node.toId -> (parameters -> SnapshotOrdinal.unsafeApply(1L))))
      )
      gates = Map[AppEnvironment, SnapshotOrdinal](AppEnvironment.Mainnet -> gate)
      consensus = mkGlobalSnapshotConsensusFunctions(
        environment = AppEnvironment.Mainnet,
        rewards = rewards,
        configProvider = provider,
        withdrawalDelay = legacyDelay,
        immediateWithdrawal = gates
      )
      acceptance = mkGlobalSnapshotAcceptanceManager(
        environment = AppEnvironment.Mainnet,
        configProvider = provider,
        withdrawalDelay = legacyDelay,
        immediateWithdrawal = gates
      )
      recreation = GlobalSnapshotContextFunctions
        .make[IO](acceptance, updateDelegatedStakeAcceptanceManager, legacyDelay, SnapshotOrdinal.MinValue, SnapshotOrdinal.MinValue)
      supplyBefore <- CurrentDagSupply.calculate(info).liftTo[IO]
      // (ordinal, epoch, trigger, expected outcome)
      cases = List(
        ("below the gate, inside the legacy wait", gate.value.value - 1L, ep(10L), TimeTrigger: ConsensusTrigger, "pending"),
        ("below the gate, event trigger", gate.value.value - 1L, ep(10L), EventTrigger: ConsensusTrigger, "pending"),
        (
          "below the gate, legacy wait over (legacy bugs kept)",
          gate.value.value - 1L,
          ep(27914L),
          EventTrigger: ConsensusTrigger,
          "legacy"
        ),
        ("at the gate", gate.value.value, ep(10L), TimeTrigger: ConsensusTrigger, "fixed"),
        ("at the gate, event trigger", gate.value.value, ep(10L), EventTrigger: ConsensusTrigger, "fixed"),
        ("above the gate", gate.value.value + 1L, ep(10L), TimeTrigger: ConsensusTrigger, "fixed"),
        // A withdrawal is released once the epoch has advanced 1 past its acceptance epoch, so an event-triggered
        // snapshot in the acceptance epoch keeps it pending at and after the gate; the next epoch releases it.
        ("at the gate, event trigger in the acceptance epoch", gate.value.value, ep(0L), EventTrigger: ConsensusTrigger, "pending"),
        ("above the gate, event trigger in the acceptance epoch", gate.value.value + 1L, ep(0L), EventTrigger: ConsensusTrigger, "pending"),
        ("at the gate, first epoch after acceptance", gate.value.value, ep(1L), TimeTrigger: ConsensusTrigger, "fixed"),
        ("above the gate, event trigger one epoch after acceptance", gate.value.value + 1L, ep(1L), EventTrigger: ConsensusTrigger, "fixed")
      )
      expectations <- cases.traverse {
        case (label, ordinalValue, epoch, trigger, outcome) =>
          val ordinal = SnapshotOrdinal.unsafeApply(ordinalValue)
          val previousEpoch = if (trigger == TimeTrigger) EpochProgress(NonNegLong.unsafeFrom(epoch.value.value - 1L)) else epoch
          for {
            genesis <- GlobalIncrementalSnapshot.fromGlobalSnapshot[IO](GlobalSnapshot.mkGenesis(Map.empty, previousEpoch))
            previousOrdinal = SnapshotOrdinal(NonNegLong.unsafeFrom(ordinalValue - 1L))
            previousProof <- info.stateProof[IO](previousOrdinal)
            previous <- Signed
              .forAsyncHasher[IO, GlobalIncrementalSnapshot](
                genesis.copy(ordinal = previousOrdinal, stateProof = previousProof),
                operatorKey
              )
            proposal <- consensus.createProposalArtifact(
              previousOrdinal,
              previous,
              info,
              h,
              trigger,
              Set.empty,
              Set(node),
              _ => None.pure[IO]
            )
            (artifact, producedInfo, _) = proposal
            signedArtifact <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](artifact, operatorKey)
            replayedInfo <- recreation.createContext(info, previous, signedArtifact, _ => None.pure[IO])
            replayedProof <- replayedInfo.stateProof[IO](ordinal)
            producedHash <- h.hash(producedInfo)
            replayedHash <- h.hash(replayedInfo)
            supplyAfter <- CurrentDagSupply.calculate(producedInfo).liftTo[IO]
          } yield {
            val delegatorPayouts = artifact.rewards.toList.filter(_.destination == delegator).map(_.amount.value.value)
            val delegatorBalance = producedInfo.balances.get(delegator).map(_.value.value).getOrElse(0L)
            val pending = producedInfo.delegatedStakesWithdrawals.flatMap(_.get(delegator)).map(_.size).getOrElse(0)
            val delegatorLocks = producedInfo.activeTokenLocks.flatMap(_.get(delegator)).map(_.size).getOrElse(0)
            val supplyDelta = supplyAfter.value.value - supplyBefore.value.value
            val outcomeChecks = outcome match {
              case "pending" =>
                expect(delegatorPayouts.isEmpty, s"$label: nothing is paid")
                  .and(expect(pending == 4, s"$label: all four withdrawals stay pending"))
                  .and(expect(delegatorBalance == 10000L, s"$label: balance unchanged"))
              case "legacy" =>
                expect
                  .same(List(2000L), delegatorPayouts)
                  .and(expect(delegatorBalance == 10000L + 100L + 600L + 50L + 50L + 2000L, s"$label: double unlock and one reward"))
                  .and(
                    expect(supplyDelta == 50L - 1350L - 700L - 500L, s"$label: supply changes by the double credit minus dropped rewards")
                  )
              case _ =>
                expect
                  .same(List(1350L + 2000L + 700L), delegatorPayouts)
                  .and(
                    expect(delegatorBalance == 10000L + 100L + 600L + 50L + 1350L + 2000L + 700L, s"$label: principal once, rewards summed")
                  )
                  .and(expect(pending == 0, s"$label: every pending withdrawal is released"))
                  .and(expect(delegatorLocks == 1, s"$label: only the active stake's lock remains"))
                  .and(
                    if (trigger == EventTrigger)
                      expect(supplyDelta == -500L, s"$label: only the duplicate reward on the shared lock leaves supply")
                    else success
                  )
            }
            expect(replayedInfo == producedInfo, s"$label: replay equals production")
              .and(expect(replayedProof == artifact.stateProof, s"$label: replayed state proof equals the signed proof"))
              .and(expect(replayedHash == producedHash, s"$label: full state encoding matches"))
              .and(outcomeChecks)
          }
      }
    } yield expectations.reduce(_ and _)
  }

  // The gate snapshot built on real mainnet state. Runs only when MAINNET_COMBINED_JSON points
  // at a `/global-snapshots/latest/combined` download. MAINNET_ALL_STAKES_WITHDRAWN=true first moves every active stake
  // into a pending withdrawal from the previous epoch, so the gate snapshot releases all of them at once.
  test("immediate withdrawal gate on real mainnet state") { res =>
    implicit val (_, ks, j, h, sp, m) = res
    implicit val hs = HasherSelector.forSyncAlwaysCurrent(h)
    val path = Option(System.getenv("MAINNET_COMBINED_JSON"))
    val allStakes = Option(System.getenv("MAINNET_ALL_STAKES_WITHDRAWN")).contains("true")
    for {
      _ <- ignore("MAINNET_COMBINED_JSON not set").whenA(path.isEmpty)
      raw <- IO.blocking(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path.get)), "UTF-8"))
      combined <- IO.fromEither(io.circe.parser.decode[(Signed[GlobalIncrementalSnapshot], GlobalSnapshotInfo)](raw))
      (lastArtifact, loadedInfo) = combined
      keyPair <- KeyPairGenerator.makeKeyPair[IO]
      node = PeerId.fromPublic(keyPair.getPublic)
      info =
        if (!allStakes) loadedInfo
        else {
          val moved = loadedInfo.activeDelegatedStakes.getOrElse(SortedMap.empty[Address, SortedSet[DelegatedStakeRecord]]).map {
            case (address, records) =>
              address -> records.map(r => PendingDelegatedStakeWithdrawal(r.event, r.rewards, r.createdAt, lastArtifact.epochProgress))
          }
          val existing =
            loadedInfo.delegatedStakesWithdrawals.getOrElse(SortedMap.empty[Address, SortedSet[PendingDelegatedStakeWithdrawal]])
          loadedInfo.copy(
            activeDelegatedStakes = Some(SortedMap.empty),
            delegatedStakesWithdrawals = Some(existing |+| moved)
          )
        }
      gate = lastArtifact.ordinal.next
      gates = Map[AppEnvironment, SnapshotOrdinal](AppEnvironment.Mainnet -> gate)
      config = DefaultDelegatedRewardsConfigProvider.getConfig()
      rewards = GlobalDelegatedRewardsDistributor.make[IO](AppEnvironment.Mainnet, config)
      legacyDelay = EpochProgress(27914L)
      consensus = mkGlobalSnapshotConsensusFunctions(
        environment = AppEnvironment.Mainnet,
        rewards = rewards,
        configProvider = DefaultDelegatedRewardsConfigProvider,
        withdrawalDelay = legacyDelay,
        immediateWithdrawal = gates
      )
      acceptance = mkGlobalSnapshotAcceptanceManager(
        environment = AppEnvironment.Mainnet,
        configProvider = DefaultDelegatedRewardsConfigProvider,
        withdrawalDelay = legacyDelay,
        immediateWithdrawal = gates
      )
      recreation = GlobalSnapshotContextFunctions
        .make[IO](acceptance, updateDelegatedStakeAcceptanceManager, legacyDelay, SnapshotOrdinal.MinValue, SnapshotOrdinal.MinValue)
      started <- IO.monotonic
      proposal <- consensus.createProposalArtifact(
        lastArtifact.ordinal,
        lastArtifact,
        info,
        h,
        TimeTrigger,
        Set.empty,
        Set(node),
        _ => None.pure[IO]
      )
      built <- IO.monotonic
      (artifact, producedInfo, _) = proposal
      signedArtifact <- Signed.forAsyncHasher[IO, GlobalIncrementalSnapshot](artifact, keyPair)
      replayedInfo <- recreation.createContext(info, lastArtifact, signedArtifact, _ => None.pure[IO])
      replayed <- IO.monotonic
      replayedProof <- replayedInfo.stateProof[IO](artifact.ordinal)
      artifactJson = io.circe.Encoder[GlobalIncrementalSnapshot].apply(artifact).noSpaces
      supplyBefore <- CurrentDagSupply.calculate(info).liftTo[IO]
      supplyAfter <- CurrentDagSupply.calculate(producedInfo).liftTo[IO]
      released = info.delegatedStakesWithdrawals.getOrElse(SortedMap.empty[Address, SortedSet[PendingDelegatedStakeWithdrawal]])
      remaining = producedInfo.delegatedStakesWithdrawals.map(_.values.map(_.size).sum).getOrElse(0)
      report = Map(
        "allStakesWithdrawn" -> allStakes.toString,
        "lastOrdinal" -> lastArtifact.ordinal.value.value.toString,
        "pendingBefore" -> released.values.map(_.size).sum.toString,
        "pendingAfter" -> remaining.toString,
        "rewardTxs" -> artifact.rewards.size.toString,
        "artifactJsonBytes" -> artifactJson.length.toString,
        "buildMillis" -> (built - started).toMillis.toString,
        "replayMillis" -> (replayed - built).toMillis.toString,
        "supplyBefore" -> supplyBefore.value.value.toString,
        "supplyAfter" -> supplyAfter.value.value.toString
      )
      _ <- IO.blocking {
        val out = Option(System.getenv("MAINNET_REPORT_DIR")).getOrElse("/tmp")
        val name = if (allStakes) "stage3-all-stakes" else "stage3-pending"
        java.nio.file.Files.write(
          java.nio.file.Paths.get(s"$out/$name-report.json"),
          io.circe.Encoder[Map[String, String]].apply(report).spaces2.getBytes("UTF-8")
        )
        java.nio.file.Files.write(
          java.nio.file.Paths.get(s"$out/$name-info.json"),
          io.circe.Encoder[GlobalSnapshotInfo].apply(producedInfo).noSpaces.getBytes("UTF-8")
        )
        java.nio.file.Files.write(java.nio.file.Paths.get(s"$out/$name-artifact.json"), artifactJson.getBytes("UTF-8"))
      }
    } yield
      expect(replayedInfo == producedInfo, "replay equals production on mainnet state")
        .and(expect(replayedProof == artifact.stateProof, "replayed state proof equals the produced proof"))
        .and(expect(remaining == 0, "every pending withdrawal is released at the gate"))
  }

  // Back-pay on real mainnet state: the same snapshot is built twice, without and with the back-pay list moved to its
  // epoch. Rewards must differ by exactly the listed amount for each listed address and by nothing for anyone else.
  test("reward back-pay on real mainnet state pays every listed address exactly its amount") { res =>
    implicit val (_, ks, j, h, sp, m) = res
    implicit val hs = HasherSelector.forSyncAlwaysCurrent(h)
    val path = Option(System.getenv("MAINNET_COMBINED_JSON"))
    for {
      _ <- ignore("MAINNET_COMBINED_JSON not set").whenA(path.isEmpty)
      raw <- IO.blocking(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path.get)), "UTF-8"))
      combined <- IO.fromEither(io.circe.parser.decode[(Signed[GlobalIncrementalSnapshot], GlobalSnapshotInfo)](raw))
      (lastArtifact, info) = combined
      keyPair <- KeyPairGenerator.makeKeyPair[IO]
      node = PeerId.fromPublic(keyPair.getPublic)
      epoch = lastArtifact.epochProgress.next
      baseConfig = DefaultDelegatedRewardsConfigProvider.getConfig()
      backpay = DelegatedStakeRewardBackpay.oneTimeRewards.map(_.copy(epoch = epoch))
      withBackpayConfig = baseConfig.copy(oneTimeRewards =
        baseConfig.oneTimeRewards.updated(
          AppEnvironment.Mainnet,
          baseConfig.oneTimeRewards.getOrElse(AppEnvironment.Mainnet, List.empty) ++ backpay
        )
      )
      withBackpayProvider = new DelegatedRewardsConfigProvider { def getConfig(): DelegatedRewardsConfig = withBackpayConfig }
      build = (config: DelegatedRewardsConfig, provider: DelegatedRewardsConfigProvider) =>
        mkGlobalSnapshotConsensusFunctions(
          environment = AppEnvironment.Mainnet,
          rewards = GlobalDelegatedRewardsDistributor.make[IO](AppEnvironment.Mainnet, config),
          configProvider = provider,
          withdrawalDelay = EpochProgress(27914L)
        ).createProposalArtifact(lastArtifact.ordinal, lastArtifact, info, h, TimeTrigger, Set.empty, Set(node), _ => None.pure[IO])
      without <- build(baseConfig, DefaultDelegatedRewardsConfigProvider)
      withIt <- build(withBackpayConfig, withBackpayProvider)
      paid = (a: GlobalIncrementalSnapshot) => a.rewards.toList.groupMapReduce(_.destination)(_.amount.value.value)(_ + _)
      before = paid(without._1)
      after = paid(withIt._1)
      addresses = before.keySet ++ after.keySet
      diff = addresses.toList.map(a => a -> (after.getOrElse(a, 0L) - before.getOrElse(a, 0L))).filter(_._2 != 0L).toMap
      expected = DelegatedStakeRewardBackpay.oneTimeRewards.map(r => r.address -> r.amount.value.value).toMap
      supplyWithout <- CurrentDagSupply.calculate(without._2).liftTo[IO]
      supplyWith <- CurrentDagSupply.calculate(withIt._2).liftTo[IO]
    } yield
      expect
        .same(expected, diff)
        .and(expect.same(DelegatedStakeRewardBackpay.totalDatum, supplyWith.value.value - supplyWithout.value.value))
        .and(expect(expected.size == DelegatedStakeRewardBackpay.oneTimeRewards.size, "one entry per address"))
  }

}
