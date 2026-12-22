/**
 * Strict canonical RFC 8259 JSON codec for Kintsugi.
 *
 * <p>Enforces Lifted Format v0 rules: UTF-8 without BOM, LF line endings, trailing newline in pretty
 * canonical output, UTF-16 code-unit key ordering (RFC 8785), integer-only numbers (no fractions or
 * exponents), no duplicate object keys, no comments, no loose commas or colons, no lone UTF-16
 * surrogates, and no string/number coercion. Pure Java 17 using only Android API 28+ standard
 * library APIs and zero runtime dependencies.
 */
package sozo.kintsugi.json;
