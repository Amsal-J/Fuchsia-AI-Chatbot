package fuchsia;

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

    /** In a "wrote:" line, the name sits between the time and the <email> (group 1) */
    static final Pattern NAME_IN_WROTE_LINE = Pattern.compile("(?:AM|PM),?\\s+(.+?)\\s*<", CI);

    private EmailRules() {}
}