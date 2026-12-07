// SPDX-License-Identifier: Apache-2.0
// FISCO BCOS 3.x supports Solidity 0.4.25 to 0.8.11 (3.8.0 change log); keep the pragma inside that range.
pragma solidity ^0.8.11;

/**
 * @title TrustLedger
 * @notice Evidence contract behind LedgerService (ADR-0002). It stores only hashes,
 *         receivable states and the history of both. Raw documents stay in MinIO.
 *
 * Rules:
 *  - Only the owner (the ledger service account) can write.
 *  - anchorHash is idempotent: the same (businessKey, hash) is accepted again as a no-op;
 *    a different hash for an anchored key is rejected. A new document version needs a new key.
 *  - recordStateChange is a compare-and-set: the caller states the state it expects
 *    (`fromState`); illegal transitions are rejected. Replaying a change that is already
 *    applied (current == toState and the last change was fromState -> toState) is a no-op.
 *
 * Business keys are opaque ids such as "RCV-2026-000123". Never put personal data in a key:
 * every node of the consortium can read it.
 */
contract TrustLedger {
    uint8 public constant KIND_ANCHOR = 1;
    uint8 public constant KIND_STATE = 2;

    // Receivable states. 0 means "no state recorded yet".
    uint8 public constant STATE_NONE = 0;
    uint8 public constant STATE_CREATED = 1;
    uint8 public constant STATE_CONFIRMED = 2;
    uint8 public constant STATE_FINANCING_REQUESTED = 3;
    uint8 public constant STATE_FINANCED = 4;
    uint8 public constant STATE_SETTLED = 5;
    uint8 public constant STATE_CANCELLED = 6;

    struct Record {
        uint8 kind;
        bytes32 hash;
        uint8 fromState;
        uint8 toState;
        uint256 blockNumber;
        uint256 timestamp;
    }

    address public owner;

    mapping(bytes32 => bytes32) private anchors;
    mapping(bytes32 => uint8) private states;
    mapping(bytes32 => uint8) private lastFrom;
    mapping(bytes32 => Record[]) private histories;

    event HashAnchored(bytes32 indexed keyHash, string businessKey, bytes32 hash);
    event StateChanged(bytes32 indexed keyHash, string businessKey, uint8 fromState, uint8 toState);
    event OwnershipTransferred(address indexed previousOwner, address indexed newOwner);

    modifier onlyOwner() {
        require(msg.sender == owner, "TL: caller is not the owner");
        _;
    }

    constructor() {
        owner = msg.sender;
    }

    function transferOwnership(address newOwner) external onlyOwner {
        require(newOwner != address(0), "TL: new owner is zero");
        emit OwnershipTransferred(owner, newOwner);
        owner = newOwner;
    }

    /// @return created true when this call anchored the hash, false when it was already anchored.
    function anchorHash(string calldata businessKey, bytes32 hash) external onlyOwner returns (bool created) {
        require(bytes(businessKey).length > 0, "TL: empty business key");
        require(hash != bytes32(0), "TL: empty hash");
        bytes32 keyHash = keccak256(bytes(businessKey));
        bytes32 existing = anchors[keyHash];
        if (existing == hash) {
            return false;
        }
        require(existing == bytes32(0), "TL: hash conflict");
        anchors[keyHash] = hash;
        histories[keyHash].push(Record(KIND_ANCHOR, hash, 0, 0, block.number, block.timestamp));
        emit HashAnchored(keyHash, businessKey, hash);
        return true;
    }

    function getAnchor(string calldata businessKey) external view returns (bytes32) {
        return anchors[keccak256(bytes(businessKey))];
    }

    /// @return applied true when this call changed the state, false when it was a replay.
    function recordStateChange(string calldata businessKey, uint8 fromState, uint8 toState)
        external
        onlyOwner
        returns (bool applied)
    {
        require(bytes(businessKey).length > 0, "TL: empty business key");
        bytes32 keyHash = keccak256(bytes(businessKey));
        uint8 current = states[keyHash];
        if (current == toState && lastFrom[keyHash] == fromState && current != STATE_NONE) {
            return false;
        }
        require(current == fromState, "TL: state mismatch");
        require(isAllowed(fromState, toState), "TL: illegal transition");
        states[keyHash] = toState;
        lastFrom[keyHash] = fromState;
        histories[keyHash].push(Record(KIND_STATE, bytes32(0), fromState, toState, block.number, block.timestamp));
        emit StateChanged(keyHash, businessKey, fromState, toState);
        return true;
    }

    function getState(string calldata businessKey) external view returns (uint8) {
        return states[keccak256(bytes(businessKey))];
    }

    /// History as parallel arrays: avoids returning structs, which keeps the ABI simple for every SDK.
    function getHistory(string calldata businessKey)
        external
        view
        returns (
            uint8[] memory kinds,
            bytes32[] memory hashes,
            uint8[] memory fromStates,
            uint8[] memory toStates,
            uint256[] memory blockNumbers,
            uint256[] memory timestamps
        )
    {
        Record[] storage h = histories[keccak256(bytes(businessKey))];
        uint256 n = h.length;
        kinds = new uint8[](n);
        hashes = new bytes32[](n);
        fromStates = new uint8[](n);
        toStates = new uint8[](n);
        blockNumbers = new uint256[](n);
        timestamps = new uint256[](n);
        for (uint256 i = 0; i < n; i++) {
            Record storage r = h[i];
            kinds[i] = r.kind;
            hashes[i] = r.hash;
            fromStates[i] = r.fromState;
            toStates[i] = r.toState;
            blockNumbers[i] = r.blockNumber;
            timestamps[i] = r.timestamp;
        }
    }

    /// Receivable state machine. Mirrored in Java by ReceivableState#canTransitionTo; keep both in sync.
    function isAllowed(uint8 fromState, uint8 toState) public pure returns (bool) {
        if (fromState == STATE_NONE) return toState == STATE_CREATED;
        if (fromState == STATE_CREATED) return toState == STATE_CONFIRMED || toState == STATE_CANCELLED;
        if (fromState == STATE_CONFIRMED) {
            return toState == STATE_FINANCING_REQUESTED || toState == STATE_SETTLED || toState == STATE_CANCELLED;
        }
        if (fromState == STATE_FINANCING_REQUESTED) return toState == STATE_FINANCED || toState == STATE_CONFIRMED;
        if (fromState == STATE_FINANCED) return toState == STATE_SETTLED;
        return false;
    }
}
