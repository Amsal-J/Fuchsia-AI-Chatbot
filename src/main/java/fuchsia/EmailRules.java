package fuchsia;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * The splitting and cleaning rules, in one place. When review finds an email the parser
 * gets wrong, the fix usually belongs here: tweak or add a pattern, then add a test for it.
 */
final class EmailRules {

    /** Senders at this domain are the team; everyone else is a customer. */
    static final String TEAM_DOMAIN = "fuchsiashoes.com";

    private static final int CI = Pattern.CASE_INSENSITIVE;

    // ---------- step 2: splitting the thread ----------

    /** Quote markers at the start of a line: ">", "> >", ">>" ... (with any spaces between) */
    static final Pattern QUOTE_PREFIX = Pattern.compile("^(\\s*>)+ ?");

    /** Gmail/iPhone separator: "On <date>, <name> <email> wrote:" */
    static final Pattern WROTE_LINE = Pattern.compile("^On\\s.+\\swrote:\\s*$", CI);

    /** The start of a "wrote:" line that may have wrapped onto the next line */
    static final Pattern WROTE_START = Pattern.compile("^On\\s.+", CI);

    /** Outlook/webmail separator, the first line of a header block: "From: <name> <email>" */
    static final Pattern FROM_LINE = Pattern.compile("^From:\\s*(.+)$", CI);

    /** The header lines that follow a FROM_LINE: skipped, and Sent/Date confirm it's a real header block */
    static final Pattern HEADER_LINE = Pattern.compile("^(Sent|Date|To|Cc|Subject|Reply-To):.*$", CI);
    static final Pattern SENT_OR_DATE_LINE = Pattern.compile("^(Sent|Date):.*$", CI);

    /** Marker lines that aren't part of any message */
    static final Pattern DIVIDER_LINE = Pattern.compile(
            "^(-{2,}\\s*(Original Message|Forwarded message)\\s*-{2,}|Original Message:?|_{10,})\\s*$", CI);

    /** An address in angle brackets: <name@example.com> (group 1 = the address) */
    static final Pattern ANGLE_ADDRESS = Pattern.compile("<([^<>\\s]+@[^<>\\s]+)>");

    /** A bare address anywhere: name@example.com */
    static final Pattern ADDRESS = Pattern.compile("[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+");

    /** In a "wrote:" line, the name sits between the time (and an optional time zone like PST) and the <email> */
    static final Pattern NAME_IN_WROTE_LINE = Pattern.compile("(?i:AM|PM)(?:\\s+[A-Z]{2,5})?,?\\s+(.+?)\\s*<");

    // ---------- step 3: cleaning ----------

    /** A short greeting line: "Hi Marcus,", "Dear Sofia,", "Hello,", "Good morning!" */
    static final Pattern GREETING_LINE = Pattern.compile(
            "^(hi|hello|hey|dear|good (morning|afternoon|evening)|greetings)\\b[^.!?\\n]{0,40}[,!:]?$", CI);

    /** The name in a greeting (group 1). Only the greeting word ignores case; the name must be Capitalized. */
    static final Pattern GREETING_NAME = Pattern.compile("^(?i:hi|hello|hey|dear)\\s+([A-Z][a-z]+)");

    /** A line that is ONLY a sign-off: everything from here down is signature */
    static final Pattern SIGN_OFF_LINE = Pattern.compile(
            "^(thanks|thank you|many thanks|thanks again|thanks so much|cheers|best|best regards|kind regards"
            + "|warm regards|warmest regards|regards|sincerely|all the best|take care)[,.!]*$", CI);

    /** Phone signatures: "Sent from my iPhone" */
    static final Pattern SENT_FROM_LINE = Pattern.compile("^sent from my .*$", CI);

    /** Attachment placeholders left in the text: "<Jennifer Mojado.png>" */
    static final Pattern ATTACHMENT_LINE = Pattern.compile("^<[^<>]+\\.(png|jpe?g|gif|pdf|heic|docx?)>$", CI);

    /** Personal info swapped for placeholders, in this order (emails first: they contain names and digits) */
    static final Pattern STREET_ADDRESS = Pattern.compile(
            "\\b\\d{1,5}\\s+(?:[A-Z][a-z]+\\s+){1,3}(?:Street|St|Avenue|Ave|Road|Rd|Drive|Dr|Crescent|Cres"
            + "|Boulevard|Blvd|Lane|Ln|Way|Court|Ct|Place|Pl)\\b\\.?(?:\\s+(?:NE|NW|SE|SW|N|S|E|W)\\b)?");
    static final Pattern POSTAL_CODE = Pattern.compile("\\b[A-Z]\\d[A-Z]\\s?\\d[A-Z]\\d\\b");   // Canadian
    static final Pattern ORDER_NUMBER = Pattern.compile("#\\s?[A-Za-z]*-?\\d{3,}");
    static final Pattern PHONE = Pattern.compile("(\\+?1[\\s.-]?)?\\(?\\b\\d{3}\\)?[\\s.-]?\\d{3}[\\s.-]?\\d{4}\\b");

    /** Words in sender names that aren't personal ("Team Fuchsia", "Fuchsia Shoes"): never redacted */
    static final Set<String> NOT_NAMES = Set.of("team", "fuchsia", "shoes", "customer", "care", "sizing");

    /** The first line after a sign-off, if it looks like a name: "Arshia", "Charlene Dunn" */
    static final Pattern SIGNATURE_NAME = Pattern.compile("^[A-Z][a-z]+(?: [A-Z][a-z]+){0,2}$");

    // ---------- contact-form emails ----------

    /** The first line of a store contact-form notification */
    static final Pattern FORM_INTRO_LINE = Pattern.compile(
            "^You received a new message from your online store.s contact form\\.?$", CI);

    /** A field label in the form: "*Name:*", "Email:", "*Country Code:*" (group 1 = the label) */
    static final Pattern FORM_FIELD_LINE = Pattern.compile("^\\*?([A-Za-z][A-Za-z ]{0,30}):\\*?$");

    /** The footer that ends the form */
    static final Pattern FORM_FOOTER_LINE = Pattern.compile("^You can enable spam filtering for contact forms.*$", CI);

    /** Labels whose text is the customer's actual message. Everything after one of these is kept as-is. */
    static final Set<String> FORM_BODY_LABELS = Set.of("body", "message", "comment", "comments");

    private EmailRules() {}
}