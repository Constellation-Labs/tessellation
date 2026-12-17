package io.constellationnetwork.node.shared.infrastructure.snapshot

import cats.effect.Async
import cats.syntax.all._

import scala.collection.immutable.{SortedMap, SortedSet}
import scala.util.control.NoStackTrace

import io.constellationnetwork.schema.GlobalSnapshotInfo
import io.constellationnetwork.schema.address.Address
import io.constellationnetwork.schema.delegatedStake.PendingDelegatedStakeWithdrawal
import io.constellationnetwork.schema.tokenLock.TokenLock
import io.constellationnetwork.schema.transaction.{RewardTransaction, TransactionAmount}
import io.constellationnetwork.security.Hasher
import io.constellationnetwork.security.hash.Hash
import io.constellationnetwork.security.signature.Signed

import eu.timepit.refined.types.numeric.PosLong

/** Withdrawal reward payouts from the immediate delegated stake withdrawal gate onward.
  *
  * Below the gate GlobalDelegatedRewardsDistributor keys released withdrawal rewards by address with `.toMap`, so an address with several
  * withdrawals released in one snapshot is paid only one of them. From the gate:
  *   - a withdrawal whose token lock is no longer active is paid nothing (its lock was already settled);
  *   - withdrawals that reference the same active token lock are settled once, at the largest recorded reward;
  *   - the settled rewards of an address are summed into one reward transaction.
  */
object DelegatedStakeWithdrawalRewards {

  case class WithdrawalRewardOverflow(address: Address, total: BigInt)
      extends RuntimeException(s"Withdrawal rewards for $address exceed the supported amount range: $total")
      with NoStackTrace

  def settle(
    expiredWithdrawals: SortedMap[Address, SortedSet[PendingDelegatedStakeWithdrawal]],
    activeTokenLockRefs: Set[Hash]
  ): Either[WithdrawalRewardOverflow, SortedSet[RewardTransaction]] =
    expiredWithdrawals.toList.traverse {
      case (address, withdrawals) =>
        val perLock = withdrawals.toList
          .filter(w => activeTokenLockRefs.contains(w.event.value.tokenLockRef))
          .groupBy(_.event.value.tokenLockRef)
          .values
          .map(ws => BigInt(ws.map(_.rewards.value.value).max))
        val total = perLock.sum
        if (total <= 0) Right(None)
        else if (!total.isValidLong) Left(WithdrawalRewardOverflow(address, total))
        else Right(Some(RewardTransaction(address, TransactionAmount(PosLong.unsafeFrom(total.toLong)))))
    }.map(txs => SortedSet.from(txs.flatten))

  def activeTokenLockRefs[F[_]: Async: Hasher](info: GlobalSnapshotInfo): F[Set[Hash]] =
    info.activeTokenLocks
      .getOrElse(SortedMap.empty[Address, SortedSet[Signed[TokenLock]]])
      .values
      .toList
      .flatten
      .traverse(_.toHashed.map(_.hash))
      .map(_.toSet)
}
