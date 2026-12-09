package io.github.yitingzhiqi.trustscf.reconcile.api;

/** Who issued a document. Part of the hashed content: the same number from another party is another document. */
public enum SourceParty {
    BUYER,
    SELLER,
    LOGISTICS,
    FINANCIER
}
