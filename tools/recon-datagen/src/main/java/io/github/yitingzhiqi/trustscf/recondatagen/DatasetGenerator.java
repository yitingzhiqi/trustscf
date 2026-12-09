package io.github.yitingzhiqi.trustscf.recondatagen;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Builds a batch of consistent document chains, then injects differences into a copy. Pure and
 * seeded: the same arguments always give the same documents, so a re-run anchors the same hashes
 * (an idempotent no-op on the chain) instead of conflicting with the first run.
 *
 * <p>Chain {@code n}: order {@code PO-n} (buyer), goods receipt {@code GR-n} (logistics), invoice
 * {@code INV-n} (seller), payment {@code PAY-n} (financier); numbers are zero-padded to four digits.
 * Cold-chain fruit: 100-1000 cases at 50.00-300.00 per case, in CNY.
 */
public final class DatasetGenerator {

    /** One injected difference, for the manifest. */
    public record Applied(Injection injection, String orderNo, String description, String expected) {
    }

    /** Documents to submit and what was done to them. */
    public record Injected(List<ReconDocument> documents, List<Applied> manifest) {
    }

    private DatasetGenerator() {
    }

    public static List<ReconDocument> originals(String batchNo, int orders, long seed, LocalDate date) {
        var random = new Random(seed);
        var docs = new ArrayList<ReconDocument>(orders * 4);
        for (int i = 1; i <= orders; i++) {
            String n = "%04d".formatted(i);
            int quantity = 100 + random.nextInt(901);
            BigDecimal unitPrice = BigDecimal.valueOf(5000 + random.nextInt(25001), 2);
            BigDecimal amount = unitPrice.multiply(BigDecimal.valueOf(quantity)).setScale(2);
            docs.add(new ReconDocument(batchNo, DocumentType.ORDER, "PO-" + n, SourceParty.BUYER, "PO-" + n, null,
                    quantity, amount, "CNY", date));
            docs.add(new ReconDocument(batchNo, DocumentType.RECEIPT, "GR-" + n, SourceParty.LOGISTICS, "PO-" + n, null,
                    quantity, null, null, date.plusDays(2)));
            docs.add(new ReconDocument(batchNo, DocumentType.INVOICE, "INV-" + n, SourceParty.SELLER, "PO-" + n, null,
                    quantity, amount, "CNY", date.plusDays(3)));
            docs.add(new ReconDocument(batchNo, DocumentType.PAYMENT, "PAY-" + n, SourceParty.FINANCIER, null,
                    "INV-" + n, null, amount, "CNY", date.plusDays(30)));
        }
        return List.copyOf(docs);
    }

    /**
     * Applies each injection {@code count} times, each time to a different, randomly chosen chain.
     *
     * @throws IllegalArgumentException when there are more injections than chains
     */
    public static Injected inject(List<ReconDocument> originals, Map<Injection, Integer> counts, long seed) {
        List<String> chains = originals.stream()
                .filter(d -> d.docType() == DocumentType.ORDER)
                .map(ReconDocument::docNo)
                .toList();
        int needed = counts.values().stream().mapToInt(Integer::intValue).sum();
        if (needed > chains.size()) {
            throw new IllegalArgumentException(
                    needed + " injections need as many orders, but the batch has " + chains.size());
        }
        var shuffled = new ArrayList<>(chains);
        Collections.shuffle(shuffled, new Random(seed ^ 0x5DEECE66DL));
        var docs = new ArrayList<>(originals);
        var manifest = new ArrayList<Applied>();
        int next = 0;
        // EnumMap for a fixed order; the copy constructor cannot take an empty non-EnumMap, so putAll.
        var ordered = new EnumMap<Injection, Integer>(Injection.class);
        ordered.putAll(counts);
        for (var entry : ordered.entrySet()) {
            for (int k = 0; k < entry.getValue(); k++) {
                String orderNo = shuffled.get(next++);
                manifest.add(apply(entry.getKey(), orderNo, docs));
            }
        }
        return new Injected(List.copyOf(docs), List.copyOf(manifest));
    }

    private static Applied apply(Injection injection, String orderNo, List<ReconDocument> docs) {
        String n = orderNo.substring("PO-".length());
        ReconDocument receipt = find(docs, DocumentType.RECEIPT, "GR-" + n);
        ReconDocument invoice = find(docs, DocumentType.INVOICE, "INV-" + n);
        ReconDocument payment = find(docs, DocumentType.PAYMENT, "PAY-" + n);
        String description = switch (injection) {
            case MISSING_RECEIPT -> {
                docs.remove(receipt);
                yield "goods receipt GR-" + n + " not submitted";
            }
            case MISSING_INVOICE -> {
                docs.remove(invoice);
                yield "invoice INV-" + n + " not submitted";
            }
            case MISSING_PAYMENT -> {
                docs.remove(payment);
                yield "payment PAY-" + n + " not submitted";
            }
            case RECEIPT_QUANTITY -> {
                int lower = Math.max(1, receipt.quantity() - Math.max(1, receipt.quantity() / 20));
                replace(docs, receipt, withQuantity(receipt, lower));
                yield "GR-" + n + " quantity changed " + receipt.quantity() + " -> " + lower + " after anchoring";
            }
            case INVOICE_QUANTITY -> {
                int higher = invoice.quantity() + 10;
                replace(docs, invoice, withQuantity(invoice, higher));
                yield "INV-" + n + " quantity changed " + invoice.quantity() + " -> " + higher + " after anchoring";
            }
            case INVOICE_AMOUNT -> {
                BigDecimal higher = scaled(invoice.amount(), "1.10");
                replace(docs, invoice, withAmount(invoice, invoice.docNo(), higher));
                yield "INV-" + n + " amount changed " + invoice.amount() + " -> " + higher + " after anchoring";
            }
            case PAYMENT_AMOUNT -> {
                BigDecimal lower = scaled(payment.amount(), "0.95");
                replace(docs, payment, withAmount(payment, payment.docNo(), lower));
                yield "PAY-" + n + " amount changed " + payment.amount() + " -> " + lower + " after anchoring";
            }
            case DUPLICATE_INVOICE -> {
                docs.add(withAmount(invoice, invoice.docNo() + "-D", invoice.amount()));
                yield "extra invoice INV-" + n + "-D (never anchored)";
            }
            case DUPLICATE_PAYMENT -> {
                docs.add(withAmount(payment, payment.docNo() + "-D", payment.amount()));
                yield "extra payment PAY-" + n + "-D (never anchored)";
            }
            case CONFLICTING_VERSION -> {
                BigDecimal altered = scaled(invoice.amount(), "1.20");
                docs.add(withAmount(invoice, invoice.docNo(), altered));
                yield "second version of INV-" + n + " with amount " + altered + " next to the anchored one";
            }
        };
        return new Applied(injection, orderNo, description, injection.expected());
    }

    private static ReconDocument find(List<ReconDocument> docs, DocumentType type, String docNo) {
        return docs.stream().filter(d -> d.docType() == type && d.docNo().equals(docNo)).findFirst().orElseThrow();
    }

    private static void replace(List<ReconDocument> docs, ReconDocument old, ReconDocument with) {
        docs.set(docs.indexOf(old), with);
    }

    private static BigDecimal scaled(BigDecimal amount, String factor) {
        return amount.multiply(new BigDecimal(factor)).setScale(2, RoundingMode.HALF_UP);
    }

    private static ReconDocument withQuantity(ReconDocument d, int quantity) {
        return new ReconDocument(d.batchNo(), d.docType(), d.docNo(), d.sourceParty(), d.orderNo(), d.invoiceNo(),
                quantity, d.amount(), d.currency(), d.issuedOn());
    }

    private static ReconDocument withAmount(ReconDocument d, String docNo, BigDecimal amount) {
        return new ReconDocument(d.batchNo(), d.docType(), docNo, d.sourceParty(), d.orderNo(), d.invoiceNo(),
                d.quantity(), amount, d.currency(), d.issuedOn());
    }
}
