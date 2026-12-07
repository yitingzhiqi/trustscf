package io.github.yitingzhiqi.trustscf.spike.ledger.fisco;

import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerUnavailableException;
import java.util.List;
import java.util.Objects;
import org.fisco.bcos.sdk.jni.common.JniException;
import org.fisco.bcos.sdk.v3.client.Client;
import org.fisco.bcos.sdk.v3.client.exceptions.ClientException;
import org.fisco.bcos.sdk.v3.codec.ContractCodecException;
import org.fisco.bcos.sdk.v3.model.TransactionReceipt;
import org.fisco.bcos.sdk.v3.transaction.manager.transactionv1.AssembleTransactionService;
import org.fisco.bcos.sdk.v3.transaction.manager.transactionv1.utils.TransactionRequestBuilder;
import org.fisco.bcos.sdk.v3.transaction.model.dto.CallResponse;
import org.fisco.bcos.sdk.v3.transaction.model.dto.TransactionResponse;
import org.fisco.bcos.sdk.v3.transaction.model.exception.ContractException;

/**
 * {@link ContractGateway} over the FISCO BCOS Java SDK 3.x "transactionv1" API: ABI-driven,
 * no generated wrapper class, so the contract ABI is the only artifact we keep in sync.
 */
public final class FiscoContractGateway implements ContractGateway {

    private final AssembleTransactionService txService;
    private final String abi;
    private final String contractAddress;

    public FiscoContractGateway(Client client, String abi, String contractAddress) {
        this(new AssembleTransactionService(Objects.requireNonNull(client, "client")), abi, contractAddress);
    }

    FiscoContractGateway(AssembleTransactionService txService, String abi, String contractAddress) {
        this.txService = Objects.requireNonNull(txService, "txService");
        this.abi = Objects.requireNonNull(abi, "abi");
        this.contractAddress = Objects.requireNonNull(contractAddress, "contractAddress");
    }

    @Override
    public WriteOutcome send(String method, List<Object> params) {
        try {
            var request = new TransactionRequestBuilder(abi, method, contractAddress).buildRequest(params);
            TransactionResponse response = txService.sendTransaction(request);
            TransactionReceipt receipt = response.getTransactionReceipt();
            if (receipt == null) {
                throw new LedgerUnavailableException(
                        "No receipt for " + method + ": " + response.getReturnMessage(), null);
            }
            String message = firstNonBlank(response.getReceiptMessages(), receipt.getMessage(), response.getReturnMessage());
            List<Object> outputs = receipt.getStatus() == 0 && response.getReturnObject() != null
                    ? AbiValues.unwrapAll(response.getReturnObject())
                    : List.of();
            long block = receipt.getBlockNumber() == null ? 0 : receipt.getBlockNumber().longValueExact();
            return new WriteOutcome(receipt.getStatus(), message, receipt.getTransactionHash(), block, outputs);
        } catch (JniException | ClientException e) {
            throw new LedgerUnavailableException("Chain unavailable while sending " + method, e);
        } catch (ContractCodecException | ContractException e) {
            throw new LedgerException("Cannot encode or decode " + method + " (ABI out of sync?)", e);
        }
    }

    @Override
    public List<Object> call(String method, List<Object> params) {
        try {
            var request = new TransactionRequestBuilder(abi, method, contractAddress).buildRequest(params);
            CallResponse response = txService.sendCall(request);
            if (response.getReturnCode() != 0) {
                throw new LedgerException("Call " + method + " failed: " + response.getReturnMessage());
            }
            return AbiValues.unwrapAll(response.getReturnObject());
        } catch (JniException | ClientException e) {
            throw new LedgerUnavailableException("Chain unavailable while calling " + method, e);
        } catch (ContractCodecException | ContractException e) {
            throw new LedgerException("Cannot encode or decode " + method + " (ABI out of sync?)", e);
        }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }
}
