package io.constellationnetwork.node.shared.infrastructure.snapshot

import cats.data.NonEmptySet

import scala.collection.immutable.{SortedMap, SortedSet}

import io.constellationnetwork.node.shared.config.DelegatedStakeRewardBackpay
import io.constellationnetwork.schema.ID.Id
import io.constellationnetwork.schema.SnapshotOrdinal
import io.constellationnetwork.schema.address.Address
import io.constellationnetwork.schema.artifact.TokenUnlock
import io.constellationnetwork.schema.balance.Balance
import io.constellationnetwork.schema.delegatedStake._
import io.constellationnetwork.schema.epoch.EpochProgress
import io.constellationnetwork.schema.tokenLock._
import io.constellationnetwork.schema.transaction.{RewardTransaction, TransactionAmount}
import io.constellationnetwork.security.hash.Hash
import io.constellationnetwork.security.hex.Hex
import io.constellationnetwork.security.signature.Signed
import io.constellationnetwork.security.signature.signature.{Signature, SignatureProof}

import eu.timepit.refined.auto._
import eu.timepit.refined.types.numeric.{NonNegLong, PosLong}
import weaver.SimpleIOSuite

object ImmediateDelegatedStakeWithdrawalSuite extends SimpleIOSuite {
  private val alice = Address("DAG0y4eLqhhXUafeE3mgBstezPTnr8L3tZjAtMWB")
  private val bob = Address("DAG07tqNLYW8jHU9emXcRTT3CfgCUoumwcLghopd")
  private val nodeA = Id(Hex("1234567890abcdef"))
  private val nodeB = Id(Hex("abcdef1234567890"))
  private val proofs = NonEmptySet.one(SignatureProof(nodeA, Signature(Hex(Hash.empty.value))))

  private val lock1 = Hash("1111111111111111111111111111111111111111111111111111111111111111")
  private val lock2 = Hash("2222222222222222222222222222222222222222222222222222222222222222")
  private val lock3 = Hash("3333333333333333333333333333333333333333333333333333333333333333")

  private def pending(
    owner: Address,
    node: Id,
    lockRef: Hash,
    stake: Long,
    rewards: Long,
    epoch: Long = 10L
  ): PendingDelegatedStakeWithdrawal =
    PendingDelegatedStakeWithdrawal(
      Signed(
        UpdateDelegatedStake.Create(owner, node.toPeerId, DelegatedStakeAmount(NonNegLong.unsafeFrom(stake)), tokenLockRef = lockRef),
        proofs
      ),
      Balance(NonNegLong.unsafeFrom(rewards)),
      SnapshotOrdinal.unsafeApply(1L),
      EpochProgress(NonNegLong.unsafeFrom(epoch))
    )

  private def tx(address: Address, amount: Long): RewardTransaction =
    RewardTransaction(address, TransactionAmount(PosLong.unsafeFrom(amount)))

  private val gate = SnapshotOrdinal.unsafeApply(1000L)
  private val legacy = EpochProgress(27914L)

  pureTest("the withdrawal limit is the legacy limit below the gate and 1 epoch from it") {
    def limit(o: Long) = GlobalSnapshotAcceptanceManager.delegatedStakeWithdrawalTimeLimitFor(SnapshotOrdinal.unsafeApply(o), gate, legacy)
    expect
      .same(legacy, limit(999L))
      .and(expect.same(EpochProgress(1L), limit(1000L)))
      .and(expect.same(EpochProgress(1L), limit(1001L)))
      .and(
        expect.same(
          legacy,
          GlobalSnapshotAcceptanceManager
            .delegatedStakeWithdrawalTimeLimitFor(
              SnapshotOrdinal.unsafeApply(Long.MaxValue - 1),
              SnapshotOrdinal.unsafeApply(Long.MaxValue),
              legacy
            )
        )
      )
  }

  pureTest("several withdrawals of one address are summed into one reward transaction") {
    val expired = SortedMap(
      alice -> SortedSet(pending(alice, nodeA, lock1, 100L, 1350L), pending(alice, nodeB, lock2, 600L, 2000L)),
      bob -> SortedSet(pending(bob, nodeA, lock3, 50L, 7L))
    )
    expect.same(
      Right(SortedSet(tx(alice, 3350L), tx(bob, 7L))),
      DelegatedStakeWithdrawalRewards.settle(expired, Set(lock1, lock2, lock3))
    )
  }

  pureTest("withdrawals with equal rewards are all paid") {
    val expired = SortedMap(alice -> SortedSet(pending(alice, nodeA, lock1, 100L, 500L), pending(alice, nodeB, lock2, 100L, 500L)))
    expect.same(Right(SortedSet(tx(alice, 1000L))), DelegatedStakeWithdrawalRewards.settle(expired, Set(lock1, lock2)))
  }

  pureTest("a token lock behind two withdrawals pays one reward, the larger") {
    val expired = SortedMap(
      alice -> SortedSet(
        pending(alice, nodeA, lock3, 50L, 700L),
        pending(alice, nodeB, lock3, 50L, 500L),
        pending(alice, nodeA, lock1, 1L, 3L)
      )
    )
    expect.same(Right(SortedSet(tx(alice, 703L))), DelegatedStakeWithdrawalRewards.settle(expired, Set(lock1, lock3)))
  }

  pureTest("a withdrawal whose token lock is no longer active is paid nothing") {
    val expired = SortedMap(alice -> SortedSet(pending(alice, nodeA, lock1, 100L, 1350L), pending(alice, nodeB, lock2, 600L, 2000L)))
    expect
      .same(Right(SortedSet(tx(alice, 2000L))), DelegatedStakeWithdrawalRewards.settle(expired, Set(lock2)))
      .and(expect.same(Right(SortedSet.empty[RewardTransaction]), DelegatedStakeWithdrawalRewards.settle(expired, Set.empty)))
  }

  pureTest("zero rewards produce no transaction") {
    val expired = SortedMap(alice -> SortedSet(pending(alice, nodeA, lock1, 100L, 0L)))
    expect.same(Right(SortedSet.empty[RewardTransaction]), DelegatedStakeWithdrawalRewards.settle(expired, Set(lock1)))
  }

  pureTest("a total above the amount range fails instead of wrapping") {
    val expired = SortedMap(
      alice -> SortedSet(pending(alice, nodeA, lock1, 1L, Long.MaxValue), pending(alice, nodeB, lock2, 1L, 1L))
    )
    expect(DelegatedStakeWithdrawalRewards.settle(expired, Set(lock1, lock2)).isLeft)
  }

  pureTest("a token lock released by several withdrawals is unlocked once") {
    def unlock(ref: Hash, amount: Long) = TokenUnlock(ref, TokenLockAmount(PosLong.unsafeFrom(amount)), None, alice)
    val unlocks = Map(alice -> List(unlock(lock3, 50L), unlock(lock3, 50L), unlock(lock1, 100L)), bob -> List(unlock(lock2, 600L)))
    expect.same(
      Map(alice -> List(unlock(lock3, 50L), unlock(lock1, 100L)), bob -> List(unlock(lock2, 600L))),
      GlobalSnapshotAcceptanceManager.deduplicateTokenUnlocks(unlocks)
    )
  }

  pureTest("the back-pay list is one entry per address, its total matches, and it stays dormant until the epoch is set") {
    val rewards = DelegatedStakeRewardBackpay.oneTimeRewards
    expect(rewards.nonEmpty)
      .and(expect.same(rewards.size, rewards.map(_.address).distinct.size))
      .and(expect.same(DelegatedStakeRewardBackpay.totalDatum, rewards.map(_.amount.value.value).sum))
      .and(expect(rewards.forall(_.epoch == DelegatedStakeRewardBackpay.epoch)))
  }

  pureTest("the mainnet delegated rewards config pays the back-pay list") {
    val mainnet = io.constellationnetwork.node.shared.config.DefaultDelegatedRewardsConfigProvider
      .getConfig()
      .oneTimeRewards(io.constellationnetwork.env.AppEnvironment.Mainnet)
    expect(DelegatedStakeRewardBackpay.oneTimeRewards.forall(mainnet.contains))
  }

}
