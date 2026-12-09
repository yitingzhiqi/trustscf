package io.github.yitingzhiqi.trustscf.reconcile.matching;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.document.StoredDocument;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Four-way matching of one batch (docs/reconcile/matching-rules.md). A pure function of the stored
 * versions: the same input always gives the same findings in the same order, which is what makes a
 * run repeatable.
 *
 * <p>Links: a receipt and an invoice point at an order by {@code orderNo}; a payment points at an
 * invoice by {@code invoiceNo}. Quantities compare exactly; amounts compare by value (2 decimals)
 * and only within one currency.
 *
 * <p>A document number that arrived in more than one version is reported once as
 * {@link DiscrepancyType#CONFLICTING_VERSIONS} and left out of every other check: until arbitration
 * says which version is genuine, any comparison with it would be a guess.
 */
public final class Reconciler {

    private record DocKey(DocumentType type, String docNo) {
    }

    private static final Comparator<DocKey> KEY_ORDER =
            Comparator.comparing(DocKey::type).thenComparing(DocKey::docNo);
    private static final Comparator<StoredDocument> DOC_ORDER = Comparator
            .comparing((StoredDocument s) -> s.document().docType())
            .thenComparing(s -> s.document().docNo())
            .thenComparing(StoredDocument::contentHash);

    public List<Discrepancy> reconcile(List<StoredDocument> versions) {
        var out = new ArrayList<Discrepancy>();

        Map<DocKey, List<StoredDocument>> byKey = new TreeMap<>(KEY_ORDER);
        versions.stream().sorted(DOC_ORDER).forEach(s -> byKey
                .computeIfAbsent(new DocKey(s.document().docType(), s.document().docNo()), k -> new ArrayList<>())
                .add(s));

        // Numbers whose documents are in dispute; checks that would need them are skipped.
        Set<String> disputedOrders = new HashSet<>();
        Set<String> ordersWithDisputedReceipts = new HashSet<>();
        Set<String> ordersWithDisputedInvoices = new HashSet<>();
        Set<String> disputedInvoices = new HashSet<>();
        Set<String> invoicesWithDisputedPayments = new HashSet<>();

        Map<String, StoredDocument> orders = new TreeMap<>();
        Map<String, List<StoredDocument>> receipts = new TreeMap<>();
        Map<String, List<StoredDocument>> invoicesByOrder = new TreeMap<>();
        Map<String, StoredDocument> invoices = new TreeMap<>();
        Map<String, List<StoredDocument>> payments = new TreeMap<>();

        byKey.forEach((key, docs) -> {
            if (docs.size() > 1) {
                ReconDocument first = docs.getFirst().document();
                out.add(new Discrepancy(DiscrepancyType.CONFLICTING_VERSIONS, first.orderNo(),
                        key.type() == DocumentType.INVOICE ? key.docNo() : first.invoiceNo(), docs, null, null, null));
                for (StoredDocument s : docs) {
                    ReconDocument d = s.document();
                    switch (d.docType()) {
                        case ORDER -> disputedOrders.add(d.docNo());
                        case RECEIPT -> ordersWithDisputedReceipts.add(d.orderNo());
                        case INVOICE -> {
                            ordersWithDisputedInvoices.add(d.orderNo());
                            disputedInvoices.add(d.docNo());
                        }
                        case PAYMENT -> invoicesWithDisputedPayments.add(d.invoiceNo());
                    }
                }
                return;
            }
            StoredDocument s = docs.getFirst();
            ReconDocument d = s.document();
            switch (d.docType()) {
                case ORDER -> orders.put(d.docNo(), s);
                case RECEIPT -> receipts.computeIfAbsent(d.orderNo(), k -> new ArrayList<>()).add(s);
                case INVOICE -> {
                    invoicesByOrder.computeIfAbsent(d.orderNo(), k -> new ArrayList<>()).add(s);
                    invoices.put(d.docNo(), s);
                }
                case PAYMENT -> payments.computeIfAbsent(d.invoiceNo(), k -> new ArrayList<>()).add(s);
            }
        });

        orders.forEach((orderNo, order) -> {
            if (!ordersWithDisputedReceipts.contains(orderNo)) {
                checkReceipts(order, receipts.getOrDefault(orderNo, List.of()), out);
            }
            if (!ordersWithDisputedInvoices.contains(orderNo)) {
                checkInvoices(order, invoicesByOrder.getOrDefault(orderNo, List.of()), out);
            }
        });
        invoices.forEach((invoiceNo, invoice) -> {
            // A disputed order silences its whole chain, payments included.
            if (!invoicesWithDisputedPayments.contains(invoiceNo)
                    && !disputedOrders.contains(invoice.document().orderNo())) {
                checkPayments(invoice, payments.getOrDefault(invoiceNo, List.of()), out);
            }
        });

        Stream.concat(receipts.values().stream(), invoicesByOrder.values().stream())
                .flatMap(List::stream)
                .filter(s -> !orders.containsKey(s.document().orderNo())
                        && !disputedOrders.contains(s.document().orderNo()))
                .sorted(DOC_ORDER)
                .forEach(s -> out.add(single(DiscrepancyType.ORPHAN_DOCUMENT, s)));
        payments.values().stream()
                .flatMap(List::stream)
                .filter(s -> !invoices.containsKey(s.document().invoiceNo())
                        && !disputedInvoices.contains(s.document().invoiceNo()))
                .sorted(DOC_ORDER)
                .forEach(s -> out.add(single(DiscrepancyType.ORPHAN_DOCUMENT, s)));
        return out;
    }

    private static void checkReceipts(StoredDocument order, List<StoredDocument> receipts, List<Discrepancy> out) {
        ReconDocument o = order.document();
        if (receipts.isEmpty()) {
            out.add(new Discrepancy(DiscrepancyType.MISSING_RECEIPT, o.docNo(), null, List.of(order), null, null,
                    null));
            return;
        }
        int received = receipts.stream().mapToInt(s -> s.document().quantity()).sum();
        if (received != o.quantity()) {
            out.add(new Discrepancy(DiscrepancyType.RECEIPT_QUANTITY_MISMATCH, o.docNo(), null, with(order, receipts),
                    received - o.quantity(), null, null));
        }
    }

    private static void checkInvoices(StoredDocument order, List<StoredDocument> invoices, List<Discrepancy> out) {
        ReconDocument o = order.document();
        if (invoices.isEmpty()) {
            out.add(new Discrepancy(DiscrepancyType.MISSING_INVOICE, o.docNo(), null, List.of(order), null, null,
                    null));
            return;
        }
        // A currency difference only rules out comparing amounts; quantities are still compared.
        boolean sameCurrency = invoices.stream().allMatch(s -> s.document().currency().equals(o.currency()));
        if (!sameCurrency) {
            out.add(new Discrepancy(DiscrepancyType.CURRENCY_MISMATCH, o.docNo(), null, with(order, invoices), null,
                    null, null));
        }
        int invoicedQuantity = invoices.stream().mapToInt(s -> s.document().quantity()).sum();
        BigDecimal invoiced = sameCurrency ? sum(invoices) : null;
        if (invoices.size() > 1) {
            out.add(new Discrepancy(DiscrepancyType.DUPLICATE_INVOICE, o.docNo(), null, with(order, invoices),
                    invoicedQuantity - o.quantity(), sameCurrency ? invoiced.subtract(o.amount()) : null,
                    sameCurrency ? o.currency() : null));
            return;
        }
        ReconDocument i = invoices.getFirst().document();
        if (invoicedQuantity != o.quantity()) {
            out.add(new Discrepancy(DiscrepancyType.INVOICE_QUANTITY_MISMATCH, o.docNo(), i.docNo(),
                    with(order, invoices), invoicedQuantity - o.quantity(), null, null));
        }
        if (sameCurrency && invoiced.compareTo(o.amount()) != 0) {
            out.add(new Discrepancy(DiscrepancyType.INVOICE_AMOUNT_MISMATCH, o.docNo(), i.docNo(),
                    with(order, invoices), null, invoiced.subtract(o.amount()), o.currency()));
        }
    }

    private static void checkPayments(StoredDocument invoice, List<StoredDocument> payments, List<Discrepancy> out) {
        ReconDocument i = invoice.document();
        if (payments.isEmpty()) {
            out.add(new Discrepancy(DiscrepancyType.MISSING_PAYMENT, i.orderNo(), i.docNo(), List.of(invoice), null,
                    null, null));
            return;
        }
        if (payments.stream().anyMatch(s -> !s.document().currency().equals(i.currency()))) {
            out.add(new Discrepancy(DiscrepancyType.CURRENCY_MISMATCH, i.orderNo(), i.docNo(), with(invoice, payments),
                    null, null, null));
            return;
        }
        BigDecimal paid = sum(payments);
        int cmp = paid.compareTo(i.amount());
        if (cmp == 0) {
            return;
        }
        DiscrepancyType type = payments.size() > 1 && cmp > 0
                ? DiscrepancyType.DUPLICATE_PAYMENT
                : DiscrepancyType.PAYMENT_AMOUNT_MISMATCH;
        out.add(new Discrepancy(type, i.orderNo(), i.docNo(), with(invoice, payments), null,
                paid.subtract(i.amount()), i.currency()));
    }

    private static Discrepancy single(DiscrepancyType type, StoredDocument s) {
        ReconDocument d = s.document();
        return new Discrepancy(type, d.orderNo(), d.docType() == DocumentType.INVOICE ? d.docNo() : d.invoiceNo(),
                List.of(s), null, null, null);
    }

    private static List<StoredDocument> with(StoredDocument head, List<StoredDocument> tail) {
        var all = new ArrayList<StoredDocument>(tail.size() + 1);
        all.add(head);
        tail.stream().sorted(DOC_ORDER).forEach(all::add);
        return all;
    }

    private static BigDecimal sum(List<StoredDocument> docs) {
        return docs.stream().map(s -> s.document().amount()).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
