# ledger-fisco spike (T006)

One-off verification of FISCO BCOS and the `LedgerService` draft on the
[ADR-001](../../docs/adr/0001-build-tool-and-version-matrix.md) matrix (JDK 25). Services must never depend
on anything here; P1's `ledger` service will copy the reviewed parts.

## What is here

| Package / file | Role |
|---|---|
| `api/` | `LedgerService` and its value types and exceptions. No third-party imports. |
| `inmemory/InMemoryLedgerService` | Reference implementation with the contract's exact semantics, for unit tests of business services. |
| `fisco/FiscoLedgerService` | Adapter: domain types to ABI values, revert reasons to typed exceptions. |
| `fisco/FiscoContractGateway` | The only class that touches the SDK (`AssembleTransactionService`, ABI-driven, no generated wrapper). |
| `resources/contracts/TrustLedger.{abi,bin}` | Build output of [`contracts/ledger/TrustLedger.sol`](../../contracts/ledger/README.md), solc 0.8.11. |

## Tests

| Test | Runs in | Covers |
|---|---|---|
| `LedgerServiceContract` | (abstract) | the behaviour every implementation must have: anchor, idempotent replay, request-id replay after a state rollback, request-id reuse, conflict, verify MATCH/MISMATCH/NOT_ANCHORED, full lifecycle, stale `from`, illegal and terminal transitions, history order |
| `InMemoryLedgerServiceTest` | `make verify` | the suite above + three writers racing from the same state, exactly one wins |
| `FiscoLedgerServiceTest` | `make verify` | revert mapping, retryable vs not, no transaction for an obviously illegal request, uint8 encoding, history decoding, ms/s timestamps |
| `FiscoSdkJdkCompatTest` | `make verify` | SDK on JDK 25 without a chain: ECDSA and SM2 sign/verify, ABI encoding from the committed ABI, native `bcos-sdk-jni` loads and creates a key pair |
| `ReceivableStateTest` | `make verify` | transition table pinned; Java codes and transitions equal the ones parsed from the `.sol` file |
| `FiscoLedgerServiceIT` | `make test-integration` with `FISCO_CONFIG` set | the shared suite against a real chain, on a freshly deployed contract |

## Run against a chain (remote environment only)

The chain is a middleware and runs on the remote host, never on a laptop (AGENTS.md 5.1).
Its RPC port is reached through an SSH tunnel, never opened to the internet.

1. On the remote host, build a single-node air chain (enough for development; 4 nodes for a PBFT demo later):

   ```bash
   cd /opt/trustscf/data/fisco
   curl -#LO https://github.com/FISCO-BCOS/FISCO-BCOS/releases/download/v3.12.1/build_chain.sh
   # build_chain.sh downloads tassl from Tencent COS, which returned 403 from AWS. For a non-SM chain the
   # system OpenSSL 3 works in its place:
   mkdir -p ~/.fisco && ln -sf "$(command -v openssl)" ~/.fisco/tassl-1.1.1b
   # It also downloads get_account.sh from COS (403). Pass an admin address instead: generate a secp256k1
   # key with openssl on the host, derive the address (keccak256 of the public key, last 20 bytes), keep
   # the key on the host (mode 600). -a turns on auth mode; deploying and calling the contract still works.
   bash build_chain.sh -l 127.0.0.1:1 -p 30300,20200 -D -a 0x<admin address>   # -D: official Docker image
   # Set listen_ip = 127.0.0.1 for [p2p], [rpc] and [web3_rpc] in nodes/127.0.0.1/node0/config.ini
   bash nodes/127.0.0.1/start_all.sh
   ```

   Docker Hub has no `fiscobcos:v3.8.0` image (3.x tags: v3.0.0 to v3.7.1 and v3.12.1), so the node runs 3.12.1
   while the Java SDK stays at 3.8.0, the latest on Maven Central. The IT passed with this pair.

2. Copy `nodes/127.0.0.1/sdk/*` (CA, SDK cert and key) to the machine running the test, into a directory outside the
   repository. Never commit them.
3. Open a tunnel: `ssh -N -L 20200:127.0.0.1:20200 <remote>`.
4. Write a `config.toml` next to the certs (template: SDK docs, section "配置说明"), with
   `peers=["127.0.0.1:20200"]` and `certPath` pointing to that directory.
5. Run:

   ```bash
   FISCO_CONFIG=/path/outside/repo/config.toml ./mvnw -pl spikes/ledger-fisco verify
   ```

   Or run it on the remote host itself, in a throwaway JDK 25 container (how it was verified on 2026-12-08):

   ```bash
   docker run --rm --network host --memory 1200m -e MAVEN_OPTS=-Xmx512m \
     -v ~/trustscf-t006:/src -v ~/fisco-sdk:/fisco-sdk:ro -v trustscf-m2:/root/.m2 -w /src \
     -e FISCO_CONFIG=/fisco-sdk/config.toml eclipse-temurin:25.0.5.1_2-jdk-noble \
     ./mvnw -B -ntp -pl spikes/ledger-fisco -am verify
   ```

For an automated temporary node and TrustLedger deployment, see [`tools/demo/fisco/chain.sh`](../../tools/demo/fisco/chain.sh).

## Findings worth knowing

- **JDK 25 works** for everything that can run without a chain, including the native JNI library.
- The SDK loads native code with `System.load` (`bcos-sdk-jni`, `webank-blockchain-java-crypto`). JDK 24+ prints a
  "restricted method" warning and a future JDK will block it (JEP 472). This module's tests pass
  `--enable-native-access=ALL-UNNAMED`; the ledger service's container must start with the same flag.
- `webank-blockchain-java-crypto` 1.0.3 declares Lombok with compile scope; it is excluded here.
- The same library unpacks its native code (`libffi_java_sdk.so`) at first use into `${user.home}/.fisco/nativeutils`,
  or into the directory named by the system property `java.library.ffipath` when set
  (`com.webank.wedpr.utils.NativeUtils`, checked with javap). With a read-only root file system (the #9 Helm chart)
  the ledger service must get a writable directory for it: mount an `emptyDir` (for example at `/tmp`) and start the
  JVM with `-Djava.library.ffipath=/tmp/fisco-native` (or a writable `-Duser.home`), next to
  `--enable-native-access=ALL-UNNAMED`. Without it, crypto initialisation fails when the service starts.
- `TransactionResponse.getResults()` and `ContractCodec(CryptoSuite, boolean)` are deprecated in SDK 3.8.0; the
  adapter uses `getReturnObject()` and `ContractCodec(Hash, boolean)`. `AbiValues` accepts ABI types, plain Java
  values and hex strings, because the exact runtime shape of `getReturnObject()` is confirmed only by the IT.
- FISCO BCOS reports `block.timestamp` in milliseconds (Ethereum: seconds); the adapter accepts both.
- Verified on a real chain (2026-12-08, node 3.12.1, JDK 25): 44 unit tests and 11 IT cases pass. Peak memory of the
  test container was about 440 MiB; the node itself uses about 20 MiB at rest.
- failsafe prints "Corrupted channel by directly writing to native stream": the SDK's native code writes to stdout.
  Harmless.
