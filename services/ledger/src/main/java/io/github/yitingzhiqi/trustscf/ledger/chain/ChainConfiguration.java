package io.github.yitingzhiqi.trustscf.ledger.chain;

import io.github.yitingzhiqi.trustscf.ledger.LedgerProperties;
import io.github.yitingzhiqi.trustscf.ledger.LedgerProperties.ChainMode;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerService;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicReference;
import org.fisco.bcos.sdk.v3.BcosSDK;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Chooses the {@link LedgerService} implementation from {@code trustscf.ledger.chain.mode}. */
@Configuration(proxyBeanMethods = false)
class ChainConfiguration {

    @Bean
    LedgerService ledgerService(LedgerProperties properties, Clock clock,
            ObjectProvider<LazyContractGateway> fiscoGateway) {
        ChainMode mode = properties.chain().mode();
        if (mode == null) {
            throw new IllegalStateException(
                    "Set trustscf.ledger.chain.mode (TRUSTSCF_LEDGER_CHAIN_MODE) to FISCO or IN_MEMORY");
        }
        return switch (mode) {
            case IN_MEMORY -> new InMemoryLedgerService(clock);
            case FISCO -> new FiscoLedgerService(fiscoGateway.getObject());
        };
    }

    /** Built only in FISCO mode; Spring calls {@code close()} on shutdown, which stops the SDK. */
    @Bean
    @ConditionalOnProperty(name = "trustscf.ledger.chain.mode", havingValue = "FISCO")
    LazyContractGateway fiscoContractGateway(LedgerProperties properties) {
        LedgerProperties.Fisco fisco = properties.chain().fisco();
        if (isBlank(fisco.configFile()) || isBlank(fisco.contractAddress())) {
            throw new IllegalStateException(
                    "FISCO mode needs trustscf.ledger.chain.fisco.config-file and contract-address (FISCO_CONFIG, "
                            + "TRUSTSCF_LEDGER_CONTRACT_ADDRESS)");
        }
        var sdk = new AtomicReference<BcosSDK>();
        return new LazyContractGateway(() -> {
            // Reuse an SDK built by an earlier, half-failed attempt instead of leaking it.
            // The account key comes from config.toml ([account]); that account owns the contract.
            BcosSDK built = sdk.updateAndGet(s -> s != null ? s : BcosSDK.build(fisco.configFile()));
            return new FiscoContractGateway(built.getClient(fisco.group()), TrustLedgerArtifacts.abi(),
                    fisco.contractAddress());
        }, () -> {
            BcosSDK built = sdk.get();
            if (built != null) {
                built.stopAll();
            }
        });
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
