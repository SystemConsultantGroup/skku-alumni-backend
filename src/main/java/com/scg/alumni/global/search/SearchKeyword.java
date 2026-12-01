package com.scg.alumni.global.search;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.lucene.analysis.ko.KoreanTokenizer;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;
import org.apache.lucene.util.AttributeFactory;

public final class SearchKeyword {
    private static final int CASE_INSENSITIVE = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    private final Pattern literal;
    private final String containsPattern;
    private final boolean singleCharacter;
    private final boolean korean;

    public SearchKeyword(String value) {
        this(value, Pattern.quote(value));
    }

    private SearchKeyword(String value, String expression) {
        literal = Pattern.compile(expression, CASE_INSENSITIVE);
        containsPattern = "%" + value.toLowerCase(Locale.ROOT)
                .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        singleCharacter = value.codePointCount(0, value.length()) == 1;
        korean = value.codePoints().anyMatch(codePoint -> Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HANGUL);
    }

    /** Ignores spacing while measuring boundaries in the original text. */
    public static SearchKeyword ignoringWhitespace(String value) {
        String compact = value.replaceAll("\\s+", "");
        String expression = compact.codePoints()
                .mapToObj(Character::toString)
                .map(Pattern::quote)
                .collect(Collectors.joining("\\s*"));
        return new SearchKeyword(compact, expression);
    }

    public boolean usesKoreanWordBoundaries() {
        return korean && !singleCharacter;
    }

    public String containsPattern() {
        return containsPattern;
    }

    public boolean occursIn(String text) {
        return text != null && literal.matcher(text).find();
    }

    public boolean matchesName(String name) {
        if (name == null) return false;
        var matcher = literal.matcher(name);
        while (matcher.find()) {
            if (isWordStart(name, matcher.start()) || isWordEnd(name, matcher.end())) return true;
        }
        return false;
    }

    public int indexIn(String text) {
        if (text == null) return -1;
        var matcher = literal.matcher(text);
        while (matcher.find()) {
            int start = matcher.start();
            int end = matcher.end();
            boolean wordStart = isWordStart(text, start);
            boolean wordEnd = isWordEnd(text, end);
            if (wordStart && (singleCharacter || wordEnd)) return start;
            if (usesKoreanWordBoundaries() && spansMorphemes(text, start, end)) return start;
        }
        return -1;
    }

    private static boolean spansMorphemes(String text, int start, int end) {
        int contextStart = start;
        while (!isWordStart(text, contextStart)) {
            contextStart -= Character.charCount(text.codePointBefore(contextStart));
        }
        int contextEnd = end;
        while (!isWordEnd(text, contextEnd)) {
            contextEnd += Character.charCount(text.codePointAt(contextEnd));
        }
        try (var tokenizer = new KoreanTokenizer(AttributeFactory.DEFAULT_ATTRIBUTE_FACTORY, null,
                KoreanTokenizer.DecompoundMode.MIXED, false, false)) {
            tokenizer.setReader(new StringReader(text.substring(contextStart, contextEnd)));
            var offsets = tokenizer.addAttribute(OffsetAttribute.class);
            tokenizer.reset();
            boolean alignedStart = false;
            boolean alignedEnd = false;
            while (tokenizer.incrementToken()) {
                alignedStart |= offsets.startOffset() == start - contextStart;
                alignedEnd |= offsets.endOffset() == end - contextStart;
            }
            tokenizer.end();
            return alignedStart && alignedEnd;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static boolean isWordStart(String text, int offset) {
        return offset == 0 || !isWordCharacter(text.codePointBefore(offset));
    }

    private static boolean isWordEnd(String text, int offset) {
        return offset == text.length() || !isWordCharacter(text.codePointAt(offset));
    }

    private static boolean isWordCharacter(int codePoint) {
        return Character.isLetterOrDigit(codePoint) || switch (Character.getType(codePoint)) {
            case Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK,
                    Character.CONNECTOR_PUNCTUATION, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true;
            default -> false;
        };
    }
}
