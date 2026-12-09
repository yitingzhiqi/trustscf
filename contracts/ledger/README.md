# TrustLedger contract

Evidence contract behind `LedgerService` ([ADR-0002](../../docs/adr/0002-ledger-service-and-fisco-bcos.md)).
It stores only hashes, receivable states and their history. Raw documents stay in MinIO.

| Function | Kind | Rule |
|---|---|---|
| `anchorHash(string businessKey, bytes32 hash) returns (bool created)` | write, owner only | same hash again: no-op, returns `false`; different hash: revert `TL: hash conflict` |
| `getAnchor(string businessKey) returns (bytes32)` | read | zero when nothing is anchored |
| `recordStateChange(string businessKey, string requestId, uint8 fromState, uint8 toState) returns (bool applied)` | write, owner only | idempotent by `requestId` per key: an id already applied is a no-op returning `false`, even after the state moved on and came back; the same id with another transition reverts `TL: request id reused`; otherwise compare-and-set on `fromState` (`TL: state mismatch`) and illegal transitions revert `TL: illegal transition` |
| `getState(string businessKey) returns (uint8)` | read | |
| `getHistory(string businessKey) returns (uint8[] kinds, bytes32[] hashes, uint8[] fromStates, uint8[] toStates, uint256[] blockNumbers, uint256[] timestamps)` | read | oldest first; kind 1 = anchor, 2 = state change |
| `isAllowed(uint8 from, uint8 to) returns (bool)` | pure | the receivable state machine |
| `transferOwnership(address)` | write, owner only | |

States: `0 NONE, 1 CREATED, 2 CONFIRMED, 3 FINANCING_REQUESTED, 4 FINANCED, 5 SETTLED, 6 CANCELLED`.
The Java enum `ReceivableState` mirrors codes and transitions; `ReceivableStateTest` parses this
`.sol` file and fails when the two drift apart.

## Compile

FISCO BCOS 3.x supports Solidity 0.4.25 to 0.8.11, so the pragma is `^0.8.11` and the reviewed
build uses solc **0.8.11**, optimizer on. The ABI and bytecode are committed as
`spikes/ledger-fisco/src/main/resources/contracts/TrustLedger.{abi,bin}` and copied unchanged to
`services/ledger/src/main/resources/contracts/` (T102; `TrustLedgerArtifactsTest` fails if they differ). After changing the
contract, rebuild them with any solc 0.8.11, for example solc-js from npm (outside the repository):

```bash
npx --yes solc@0.8.11 --optimize --abi --bin -o /tmp/trustledger contracts/ledger/TrustLedger.sol
cp /tmp/trustledger/*TrustLedger.abi spikes/ledger-fisco/src/main/resources/contracts/TrustLedger.abi
cp /tmp/trustledger/*TrustLedger.bin spikes/ledger-fisco/src/main/resources/contracts/TrustLedger.bin
cp spikes/ledger-fisco/src/main/resources/contracts/TrustLedger.* services/ledger/src/main/resources/contracts/
```

The FISCO BCOS console can compile and deploy too (`deploy TrustLedger`); use the same solc version.

## Not in scope

No upgrade proxy, no roles beyond a single owner, no tokens. Changing the state machine means
deploying a new contract version; see ADR-0002 "Consequences".
