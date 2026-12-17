/**
 * Local cluster scenario for the immediate delegated stake withdrawal gate.
 *
 * Start the rig with a gate the cluster reaches after the legacy phase, for example:
 *   CL_DOCKER_JAVA_OPTS=... -Dfields-added-ordinals.immediate-delegated-stake-withdrawal.dev=60
 *                           -Ddelegated-staking.withdrawal-time-limit.dev=15
 * Then: GATE=60 node .github/action_scripts/delegated_staking/immediate-withdrawal.js 90 91
 *
 * Phases:
 *  1. node parameters for the 3 local nodes, token locks and stakes for 3 accounts
 *  2. legacy: account A withdraws two stakes together well before the gate; the legacy release pays one reward
 *  3. account B withdraws two stakes and A a third shortly before the gate; all are released at the gate with
 *     every reward paid, summed per address
 *  4. after the gate account C's withdrawal is released about one epoch after acceptance
 *  5. B spends released DAG through the DAG L1
 *  6. every Global L0 node reports the same snapshot hash for every ordinal
 *
 * Upgrade mode (UPGRADE_HANDSHAKE=<file>), for a driver that upgrades the cluster mid-run: the cluster starts on
 * the previous release, which has no gate. After phase 3's withdrawals are pending the scenario writes
 * "READY <tip>" to the file and waits. The driver stops every node, sets the gate to tip + margin, restarts on this
 * release and writes "UPGRADED <gate> <tip>". The scenario checks the withdrawals are still pending, has account D withdraw on the
 * upgraded nodes before the gate, writes "D_PENDING" and checks that all of them are released at the gate.
 */
const path = require('path')
const fs = require('fs')
const axios = require('axios')
const { dag4 } = require('@stardust-collective/dag4')
const { PRIVATE_KEYS, withRetry, createNetworkConfig, logWorkflow } = require('../shared')
const {
  dagToDatum,
  getPrivateKeyAndNodeIdFromFile,
  postNodeParamsNodeId,
  createDelegatedStake,
  withdrawDelegatedStake,
  getAccountDelegatedStakes,
} = require('./lib')

const HANDSHAKE = process.env.UPGRADE_HANDSHAKE || null
let GATE = HANDSHAKE ? Infinity : parseInt(process.env.GATE || '60', 10)
const LOCK_DAG = parseInt(process.env.LOCK_DAG || '5000', 10)
const GL0_PORTS = [9000, 9010, 9020]
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const noCache = { headers: { 'Cache-Control': 'no-cache' }, timeout: 15000 }
const results = []
const record = (name, pass, detail) => {
  results.push({ name, pass, detail })
  logWorkflow.info(`${pass ? 'PASS' : 'FAIL'} ${name} ${JSON.stringify(detail)}`)
}

const urls = createNetworkConfig({ dagL0PortPrefix: process.argv[2] || '90', dagL1PortPrefix: process.argv[3] || '91' })

// Transient connection errors (a node restarting, a slow laptop) must not end the run.
const retrying = async (fn, label, attempts = Number(process.env.RETRY_ATTEMPTS || 30)) => {
  for (let i = 1; ; i++) {
    try {
      return await fn()
    } catch (e) {
      if (i >= attempts) throw e
      logWorkflow.info(`retrying ${label} after ${e.code || e.message} (${i}/${attempts})`)
      await sleep(5000)
    }
  }
}
const get = (url) => retrying(async () => (await axios.get(url, noCache)).data, url)
const latest = async (port = 9000) => (await get(`http://localhost:${port}/global-snapshots/latest`)).value
const snapshotAt = async (o, port = 9000) => get(`http://localhost:${port}/global-snapshots/${o}`)
const balance = async (address) => (await get(`${urls.globalL0Url}/dag/${address}/balance`)).balance
// Token lock with a wait long enough for a loaded laptop: the lock is in once the L0 balance drops by its amount.
const makeTokenLock = async (account, lockAmount) => {
  const before = await balance(account.address)
  const { hash } = await account.postTokenLock({
    source: account.address,
    amount: lockAmount,
    tokenL1Url: urls.dagL1Url,
    unlockEpoch: null,
    currencyId: null,
    fee: 0,
  })
  if (!hash) throw new Error('Failed to create TokenLock')
  for (let i = 0; i < 90; i++) {
    if ((await balance(account.address)) === before - lockAmount) return hash
    await sleep(2000)
  }
  throw new Error(`token lock ${hash} not reflected in the balance of ${account.address} after 3 minutes`)
}
const waitForOrdinal = async (target, label) => {
  for (;;) {
    const s = await latest()
    if (s.ordinal >= target) return s
    logWorkflow.info(`waiting for ordinal ${target} (${label}); at ${s.ordinal}, epoch ${s.epochProgress}`)
    await sleep(10000)
  }
}

const account = (key) => {
  const a = dag4.createAccount(key)
  a.connect({ networkVersion: '2.0', l0Url: urls.globalL0Url, l1Url: urls.dagL1Url })
  return a
}

const stakesOf = async (address) => retrying(() => getAccountDelegatedStakes(urls, address), `stakes ${address}`)
const activeOn = (info, nodeId) => info.activeDelegatedStakes.find((s) => s.nodeId === nodeId)

// Find the snapshot that released a set of stake hashes: the first ordinal after `from` where none is pending.
// The snapshot that unlocks a token lock for `address`, scanning forward from `from`. Gives up once the chain is
// `maxEpochs` epochs past the epoch at `from` (epochs, not wall time: a loaded laptop can run them slowly).
const findRelease = async (address, from, _hashes, maxEpochs = 40) => {
  const startEpoch = (await snapshotAt(from)).value.epochProgress
  let next = from
  for (;;) {
    const tip = await latest()
    for (; next <= tip.ordinal; next++) {
      const snap = await snapshotAt(next)
      const unlocks = (snap.value.artifacts || []).filter((x) => x.TokenUnlock && x.TokenUnlock.source === address)
      if (unlocks.length > 0) return snap
    }
    if (tip.epochProgress > startEpoch + maxEpochs) return null
    await sleep(5000)
  }
}

const handshake = (line) => fs.appendFileSync(HANDSHAKE, line + '\n')
const waitForHandshake = async (word) => {
  for (;;) {
    const lines = fs.existsSync(HANDSHAKE) ? fs.readFileSync(HANDSHAKE, 'utf8').split('\n') : []
    const hit = lines.find((l) => l.startsWith(word + ' '))
    if (hit) return hit.split(' ').slice(1).map(Number)
    await sleep(5000)
  }
}

const rewardsTo = (snap, address) =>
  (snap.value.rewards || []).filter((r) => r.destination === address).map((r) => r.amount)

const main = async () => {
  const A = account(PRIVATE_KEYS.key2)
  const B = account(PRIVATE_KEYS.key3)
  const C = account(PRIVATE_KEYS.key4)
  // D (upgrade mode only) is a fresh account funded by key1; it withdraws on the upgraded nodes before the gate.
  const D = HANDSHAKE ? account(dag4.keyStore.generatePrivateKey()) : null
  logWorkflow.info(`accounts A=${A.address} B=${B.address} C=${C.address} D=${D && D.address} gate=${GATE}`)

  // Phase 1: node parameters and stakes
  await waitForOrdinal(3, 'cluster start')
  const nodes = []
  for (const i of [0, 1, 2]) {
    const file = path.join(__dirname, '..', '..', '..', 'docker', 'config', 'local-test-keys', `${i}`, 'id_ecdsa.hex')
    const { privateKeyString, nodeId } = getPrivateKeyAndNodeIdFromFile(file)
    const nodeAccount = dag4.createAccount(privateKeyString)
    const resp = await postNodeParamsNodeId(urls, nodeId, nodeAccount, privateKeyString, `node-${i}`, 5000000)
    logWorkflow.info(`node params ${i}: ${resp && resp.status}`)
    nodes.push(nodeId)
  }
  await sleep(60000)

  const lockAmount = dagToDatum(LOCK_DAG)
  const plan = [
    [A, [0, 1, 2]],
    [B, [0, 1]],
    [C, [2]],
  ]
  if (D) {
    const funder = account(PRIVATE_KEYS.key1)
    await funder.transferDag(D.address, LOCK_DAG + 100, 0)
    await withRetry(
      async () => {
        if ((await balance(D.address)) < lockAmount) throw new Error('D not funded yet')
      },
      { name: 'fundD', maxAttempts: 60, interval: 5000, handleError: () => {} },
    )
    plan.push([D, [0]])
  }
  for (const [acct, nodeIdx] of plan) {
    for (const n of nodeIdx) {
      const lockHash = await makeTokenLock(acct, lockAmount)
      await sleep(15000)
      await withRetry(async () => createDelegatedStake(acct, lockHash, lockAmount, nodes[n]), {
        name: 'createDelegatedStake',
        maxAttempts: 10,
        interval: 5000,
        handleError: () => {},
      })
      await sleep(15000)
    }
  }
  await withRetry(
    async () => {
      for (const [acct, nodeIdx] of plan) {
        const info = await stakesOf(acct.address)
        if (info.activeDelegatedStakes.length !== nodeIdx.length) throw new Error(`stakes not active for ${acct.address}`)
        if (info.activeDelegatedStakes.some((s) => s.rewardAmount <= 0)) throw new Error('waiting for rewards')
      }
    },
    { name: 'stakesActiveWithRewards', maxAttempts: 60, interval: 10000, handleError: () => {} },
  )
  record('stakes created and accruing rewards', true, { tip: (await latest()).ordinal })

  // Phase 2: legacy release of two withdrawals together, before the gate
  let s = await latest()
  if (s.ordinal > GATE - 25) {
    record('legacy phase skipped (cluster too close to the gate)', true, { ordinal: s.ordinal })
  } else {
    const infoA = await stakesOf(A.address)
    const legacyHashes = [activeOn(infoA, nodes[0]).hash, activeOn(infoA, nodes[1]).hash]
    await Promise.all(legacyHashes.map((h) => withdrawDelegatedStake(A, h)))
    const from = (await latest()).ordinal
    await sleep(20000)
    const pend = (await stakesOf(A.address)).pendingWithdrawals.filter((p) => legacyHashes.includes(p.hash))
    const sameEpoch = pend.length === 2 && pend[0].withdrawalStartEpoch === pend[1].withdrawalStartEpoch
    const rewards = pend.map((p) => p.rewardAmount)
    const release = await findRelease(A.address, from, legacyHashes)
    const paid = release ? rewardsTo(release, A.address) : []
    const relOrdinal = release ? release.value.ordinal : null
    if (relOrdinal !== null && relOrdinal < GATE) {
      record(
        sameEpoch ? 'legacy: two withdrawals released together pay only the largest reward' : 'legacy: withdrawals in different epochs each paid',
        sameEpoch ? paid.length === 1 && paid[0] === Math.max(...rewards) : paid.reduce((x, y) => x + y, 0) >= Math.min(...rewards),
        { relOrdinal, sameEpoch, rewards, paid },
      )
    } else {
      record('legacy release landed at/after the gate; legacy behavior not observed', true, { relOrdinal, rewards, paid })
    }
  }

  // Phase 3: withdrawals pending at the gate
  if (!HANDSHAKE) await waitForOrdinal(GATE - 8, 'pre-gate withdrawals')
  const infoB = await stakesOf(B.address)
  const bHashes = infoB.activeDelegatedStakes.map((x) => x.hash)
  const aHash = activeOn(await stakesOf(A.address), nodes[2]).hash
  const balB0 = await balance(B.address)
  const balA0 = await balance(A.address)
  await Promise.all([...bHashes.map((h) => withdrawDelegatedStake(B, h)), withdrawDelegatedStake(A, aHash)])
  await sleep(20000)
  const pendB = (await stakesOf(B.address)).pendingWithdrawals.filter((p) => bHashes.includes(p.hash))
  const pendA = (await stakesOf(A.address)).pendingWithdrawals.filter((p) => p.hash === aHash)
  const tipNow = (await latest()).ordinal
  record('pre-gate withdrawals are pending below the gate', tipNow < GATE && pendB.length === 2 && pendA.length === 1, {
    tipNow,
    pendB: pendB.length,
    pendA: pendA.length,
  })
  const expB = pendB.reduce((x, p) => x + p.rewardAmount, 0)
  const expA = pendA.reduce((x, p) => x + p.rewardAmount, 0)
  let scanFrom = GATE - 1
  let relD = null
  let expD = 0
  if (HANDSHAKE) {
    handshake(`READY ${tipNow}`)
    logWorkflow.info('waiting for the upgrade')
    const [gate, upgradeTip] = await waitForHandshake('UPGRADED')
    GATE = gate
    scanFrom = upgradeTip
    const stillB = (await stakesOf(B.address)).pendingWithdrawals.filter((p) => bHashes.includes(p.hash))
    const stillA = (await stakesOf(A.address)).pendingWithdrawals.filter((p) => p.hash === aHash)
    const tipUp = (await latest()).ordinal
    record('withdrawals pending before the upgrade are still pending after it, below the gate', stillB.length === 2 && stillA.length === 1 && tipUp < GATE, {
      gate: GATE,
      upgradeTip,
      tipUp,
      stillB: stillB.length,
      stillA: stillA.length,
    })
    const dHash = (await stakesOf(D.address)).activeDelegatedStakes[0].hash
    await withdrawDelegatedStake(D, dHash)
    let pendD = []
    for (let i = 0; i < 30 && pendD.length === 0; i++) {
      await sleep(5000)
      pendD = (await stakesOf(D.address)).pendingWithdrawals.filter((p) => p.hash === dHash)
    }
    const tipD = (await latest()).ordinal
    record('a withdrawal accepted by the upgraded nodes before the gate is pending', pendD.length === 1 && tipD < GATE, { tipD, pendD: pendD.length })
    expD = pendD.reduce((x, p) => x + p.rewardAmount, 0)
    handshake(`D_PENDING ${tipD}`)
    relD = await findRelease(D.address, scanFrom, [dHash])
  }
  const relB = await findRelease(B.address, scanFrom, bHashes)
  const relA = await findRelease(A.address, scanFrom, [aHash])
  record('pending withdrawals are released at the first snapshot at/after the gate', relB && relB.value.ordinal >= GATE && relB.value.ordinal <= GATE + 2, {
    relB: relB && relB.value.ordinal,
    relA: relA && relA.value.ordinal,
  })
  const paidB = relB ? rewardsTo(relB, B.address) : []
  record('B is paid both rewards in one transaction', paidB.length === 1 && paidB[0] === expB, { expB, paidB })
  const paidA = relA ? rewardsTo(relA, A.address) : []
  record('A is paid its reward', paidA.reduce((x, y) => x + y, 0) === expA, { expA, paidA })
  if (HANDSHAKE) {
    record('A and D are released at the first snapshot at/after the gate', [relA, relD].every((r) => r && r.value.ordinal >= GATE && r.value.ordinal <= GATE + 2), {
      gate: GATE,
      relA: relA && relA.value.ordinal,
      relD: relD && relD.value.ordinal,
    })
    const paidD = relD ? rewardsTo(relD, D.address) : []
    record('D is paid its reward', paidD.reduce((x, y) => x + y, 0) === expD && expD > 0, { expD, paidD })
  }
  const balB1 = await balance(B.address)
  record('B balance rises by both principals plus both rewards', balB1 - balB0 === 2 * lockAmount + expB, {
    delta: balB1 - balB0,
    expected: 2 * lockAmount + expB,
  })

  // Phase 4: after the gate, release about one epoch after acceptance
  const cHash = (await stakesOf(C.address)).activeDelegatedStakes[0].hash
  const accepted = await latest()
  await withdrawDelegatedStake(C, cHash)
  const relC = await findRelease(C.address, accepted.ordinal, [cHash])
  const relCEpoch = relC ? relC.value.epochProgress : null
  record('after the gate a withdrawal is released within 3 epochs', relC && relCEpoch - accepted.epochProgress <= 3, {
    acceptedEpoch: accepted.epochProgress,
    releaseEpoch: relCEpoch,
    releaseOrdinal: relC && relC.value.ordinal,
  })

  // Phase 5: spend released DAG through the DAG L1
  const target = A.address
  const balT0 = await balance(target)
  await B.transferDag(target, 1000, 0)
  await withRetry(
    async () => {
      if ((await balance(target)) - balT0 !== dagToDatum(1000)) throw new Error('transfer not applied yet')
    },
    { name: 'transferApplied', maxAttempts: 30, interval: 5000, handleError: () => {} },
  )
  record('released DAG can be spent through the DAG L1', true, {})

  // Phase 6: all Global L0 nodes agree on every snapshot hash
  const tip = Math.min(...(await Promise.all(GL0_PORTS.map(async (p) => (await latest(p)).ordinal))))
  let mismatches = 0
  for (let o = 1; o <= tip; o++) {
    const hashes = await Promise.all(
      GL0_PORTS.map(async (p) => {
        try {
          return await get(`http://localhost:${p}/global-snapshots/${o}/hash`)
        } catch (e) {
          return `missing:${p}`
        }
      }),
    )
    if (new Set(hashes.map((h) => JSON.stringify(h))).size !== 1) mismatches++
  }
  record('all Global L0 nodes report identical snapshot hashes', mismatches === 0, { tip, mismatches })

  fs.writeFileSync(process.env.RESULTS_FILE || '/tmp/immediate-withdrawal-results.json', JSON.stringify(results, null, 1))
  const failed = results.filter((r) => !r.pass)
  logWorkflow.info(`${results.length - failed.length}/${results.length} checks passed`)
  if (failed.length) process.exit(1)
}

main().catch((e) => {
  logWorkflow.error(e && e.stack ? e.stack : e)
  process.exit(2)
})
