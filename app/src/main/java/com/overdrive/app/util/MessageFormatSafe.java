package com.overdrive.app.util;

import java.text.MessageFormat;
import java.util.Locale;

/**
 * {@link MessageFormat} formatting that tolerates translator-written apostrophes.
 *
 * <p>{@code MessageFormat} treats a lone {@code '} as the opening of a quoted
 * literal run: the apostrophe itself is consumed, and everything up to the next
 * {@code '} (or end of string) is emitted verbatim — including any {@code {0}}
 * inside it, which is then never substituted.
 *
 * <p>That is a poor fit for a Crowdin-fed catalog. Elision is ordinary in many
 * of the languages we ship: French {@code l'}, {@code d'}, {@code n'};
 * Ukrainian {@code з'}; Dutch {@code {0}'s}; Turkish {@code {0}'de}. Translators
 * write these naturally and cannot reasonably be asked to type {@code ''}, so
 * the catalogs accumulate templates that silently drop apostrophes. Whether a
 * placeholder is also lost depends on where it falls relative to the quote
 * runs, i.e. on the PARITY of the apostrophes before it — which is exactly why
 * this class of bug is treacherous to reason about per-string:
 *
 * <pre>
 *   // ODD count: the run never closes, the placeholder is inside it — LOST:
 *   "З'єднання не знайдено: {0}"
 *      → "Зєднання не знайдено: {0}"                 // connection never shown
 *
 *   // EVEN count: both apostrophes drop but the run closes before {0} — kept:
 *   "L'enregistrement n'a pas été trouvé: {0}"
 *      → "Lenregistrement na pas été trouvé: clip.mp4"
 * </pre>
 *
 * <p>This helper escapes lone apostrophes immediately before formatting, so the
 * catalog can hold ordinary prose and the placeholders still resolve. Existing
 * {@code ''} pairs are left alone, making the transform safe to apply to a
 * template that was already escaped by hand.
 *
 * <p><b>Known limitation — typed subformats.</b> The escape runs once, at the
 * top level. {@code {0,choice,...}} branches are re-parsed recursively by
 * {@code MessageFormat.subformat} after {@code ChoiceFormat} has collapsed
 * {@code ''} back to {@code '}, so an apostrophe inside a choice branch that
 * also nests a placeholder is NOT protected. No shipped catalog uses typed
 * subformats ({@code {0,number}}, {@code {0,choice}}, ...), and
 * {@code ServerI18nPlaceholderRenderingTest} enforces that they stay out of the
 * catalogs until this class handles them.
 */
public final class MessageFormatSafe {

    private MessageFormatSafe() {
    }

    /**
     * Format {@code template} with {@code args}, escaping lone apostrophes first.
     *
     * <p>With no arguments the template is returned verbatim: there is no
     * placeholder to protect, so running it through {@code MessageFormat} would
     * only risk mangling text that is already correct.
     *
     * <p>On a malformed template (unbalanced braces, bad argument index) the raw
     * template is returned rather than throwing — matching the pre-existing
     * behaviour of the call sites this replaces, where a broken translation must
     * never take down a recording or an API response.
     */
    public static String format(String template, Locale locale, Object... args) {
        if (template == null) return null;
        if (args == null || args.length == 0) return template;
        try {
            MessageFormat format = (locale != null)
                    ? new MessageFormat(escapeLoneApostrophes(template), locale)
                    : new MessageFormat(escapeLoneApostrophes(template));
            return format.format(args);
        } catch (Exception e) {
            return template;
        }
    }

    /**
     * Double every apostrophe that is not already part of a {@code ''} pair.
     *
     * <p>Runs of apostrophes are handled pairwise so the transform is idempotent:
     * an already-escaped {@code ''} stays {@code ''} rather than growing to four
     * characters on each pass.
     */
    static String escapeLoneApostrophes(String template) {
        if (template.indexOf('\'') < 0) return template;

        int length = template.length();
        StringBuilder out = new StringBuilder(length + 8);
        for (int i = 0; i < length; i++) {
            char c = template.charAt(i);
            out.append(c);
            if (c == '\'') {
                out.append(c);
                // An existing pair is already escaped; consume both characters.
                if (i + 1 < length && template.charAt(i + 1) == '\'') {
                    i++;
                }
            }
        }
        return out.toString();
    }
}
