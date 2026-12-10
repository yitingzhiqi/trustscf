package io.github.yitingzhiqi.trustscf.docdatagen;

/**
 * One fact a generated document states, so that an evaluation question can be checked against it (T207).
 *
 * @param key stable machine name, e.g. {@code unit_price}
 * @param label the Chinese term used in the document, e.g. {@code 单价}
 * @param value the value exactly as written in the document
 * @param section the heading of the section that states it
 */
public record Fact(String key, String label, String value, String section) {
}
