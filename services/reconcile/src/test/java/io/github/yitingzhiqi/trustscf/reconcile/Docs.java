package io.github.yitingzhiqi.trustscf.reconcile;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import io.github.yitingzhiqi.trustscf.reconcile.document.StoredDocument;
import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicLong;

/** Builders for test documents in batch {@value #BATCH}, with ids handed out in creation order. */
public final class Docs {

    public static final String BATCH = "B-TEST";
    private static final AtomicLong IDS = new AtomicLong();

    private Docs() {
    }

    public static ReconDocument order(String no, int quantity, String amount) {
        return new ReconDocument(BATCH, DocumentType.ORDER, no, SourceParty.BUYER, no, null, quantity,
                new BigDecimal(amount), "CNY", null);
    }

    public static ReconDocument receipt(String no, String orderNo, int quantity) {
        return new ReconDocument(BATCH, DocumentType.RECEIPT, no, SourceParty.LOGISTICS, orderNo, null, quantity, null,
                null, null);
    }

    public static ReconDocument invoice(String no, String orderNo, int quantity, String amount) {
        return invoice(no, orderNo, quantity, amount, "CNY");
    }

    public static ReconDocument invoice(String no, String orderNo, int quantity, String amount, String currency) {
        return new ReconDocument(BATCH, DocumentType.INVOICE, no, SourceParty.SELLER, orderNo, null, quantity,
                new BigDecimal(amount), currency, null);
    }

    public static ReconDocument payment(String no, String invoiceNo, String amount) {
        return new ReconDocument(BATCH, DocumentType.PAYMENT, no, SourceParty.FINANCIER, null, invoiceNo, null,
                new BigDecimal(amount), "CNY", null);
    }

    public static StoredDocument stored(ReconDocument d) {
        return new StoredDocument(IDS.incrementAndGet(), d, DocumentHashing.hash(d).toHex());
    }
}
