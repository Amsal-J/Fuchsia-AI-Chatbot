package fuchsia;

import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Locale;
import java.util.Collections;
import java.util.regex.Matcher;

/**
 * The real .eml parser: raw email bytes in, cleaned question/answer pairs out.
 */
public class EmailQaParser implements QaParser {

    /** What step 1 pulls out of the raw file: who sent the newest message, and the whole thread as plain text. */
    record Email(String fromAddress, String fromName, String text) {
    }

    @Override
    public List<QaPair> parse(byte[] content) {
        throw new UnsupportedOperationException("Parser not built yet (Stage 3)"); // wired up in step 4
    }

    // ---------- step 1: read the .eml ----------

    static Email readEmail(byte[] content) {
        String fromAddress;
        String fromName;
        try {
            Session session = Session.getInstance(new Properties()); // Starts a session on Properties, needed to build
                                                                     // a message
            MimeMessage message = new MimeMessage(session, new ByteArrayInputStream(content)); // Build a message from
                                                                                               // session, using content

            Address[] from = message.getFrom(); // Check for the sender
            if (from == null || from.length == 0) { // If no sender throw a new IllegalArgumentException
                throw new IllegalArgumentException("No From header: not an email.");
            } else { // Otherwise, retrieve the sender information
                InternetAddress sender = (InternetAddress) from[0];
                fromAddress = sender.getAddress().toLowerCase(Locale.ROOT);
                fromName = sender.getPersonal();
            }

            String text = textPart(message, "text/plain"); // retrieve the text from the email in plain text
            if (text == null) { // if the plain text retrieval does not produce any results
                String html = textPart(message, "text/html"); // retrieve the text from the email in html text
                if (html != null) { // if html content is available
                    text = htmlToText(html); // convert the html to text and store it
                }
            }
            if (text == null) { // if no text is found at all from the file
                throw new IllegalArgumentException("No readable text in this email"); // throw new
                                                                                      // IllegalArgumentException for it
            }

            text = text.replace("\r\n", "\n") // clean up certain text features into one consistent format for all email
                                              // files
                    .replace('\u00A0', ' ')
                    .replace("\uFEFF", "");

            return new Email(fromAddress, fromName, text); // return the Email object
        } catch (MessagingException | IOException e) { // catch exceptions and return a message
            throw new IllegalArgumentException("Not a readable email: " + e.getMessage(), e);
        }
    }

    /** Finds the first part of the given type, digging into multipart sections. Null if there isn't one. */
    static String textPart(Part part, String mimeType) throws MessagingException, IOException {
        if (part.isMimeType(mimeType)) {
            return (String) part.getContent(); // Jakarta Mail has already decoded quoted-printable/base64
        }
        if (part.isMimeType("multipart/*")) {
            Multipart multipart = (Multipart) part.getContent();
            for (int i = 0; i < multipart.getCount(); i++) {
                String found = textPart(multipart.getBodyPart(i), mimeType); // a part can hold more parts
                if (found != null) {
                    return found;
                }
            }
        }
        return null; // images, attachments, or no part of this type
    }

    /** Fallback for HTML-only emails: line breaks kept, tags removed, common entities decoded. */
    static String htmlToText(String html) {
        return html
                .replaceAll("(?is)<(head|style|script)[^>]*>.*?</\\1>", "") // drop blocks whose text isn't message content
                .replaceAll("(?i)<br\\s*/?>", "\n") // line breaks
                .replaceAll("(?i)</(p|div|tr|li|h[1-6])>", "\n") // end of a block = new line
                .replaceAll("(?i)<hr[^>]*>", "\n") // Outlook's divider between messages
                .replaceAll("<[^>]+>", "") // every other tag
                .replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&amp;", "&"); // last, so "&amp;lt;" stays "&lt;"
    }

        // ---------- step 2: split the thread into messages ----------

    /** One message per sender in the thread, OLDEST first. Messages with no text are dropped. */
    static List<ThreadMessage> splitThread(Email email) {
        List<ThreadMessage> newestFirst = new ArrayList<>();

        List<String> lines = new ArrayList<>();  // lines variable to store cleaned lines
        for (String line: email.text().lines().toList()) {  // per line from the line split text
            lines.add(EmailRules.QUOTE_PREFIX.matcher(line).replaceFirst(""));  // add the cleaned lines to lines without their quote markers
        }

        // The message being built: it starts as the newest one, sent by the email's own From header
        String address = email.fromAddress();
        String name = email.fromName();
        List<String> body = new ArrayList<>();

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);

            if (EmailRules.WROTE_START.matcher(line).matches()
                    && !EmailRules.WROTE_LINE.matcher(line).matches()
                    && i + 1 < lines.size()) {
                String joined = line + " " + lines.get(i + 1);
                if (EmailRules.WROTE_LINE.matcher(joined).matches()) {
                    line = joined;
                    i++;
                }
            }

            if (EmailRules.WROTE_LINE.matcher(line).matches()) {
                finish(newestFirst, address, name, body);
                address = addressIn(line);
                name = nameFromWroteLine(line);
                body = new ArrayList<>();
                continue;
            }

            Matcher from = EmailRules.FROM_LINE.matcher(line);
            if (from.matches()
                    && addressIn(line) != null
                    && i + 1 < lines.size()
                    && EmailRules.SENT_OR_DATE_LINE.matcher(lines.get(i + 1)).matches()) {
                finish(newestFirst, address, name, body);
                address = addressIn(line);
                name = nameFromFromLine(from.group(1));
                body = new ArrayList<>();
                while (i + 1 < lines.size()
                            && EmailRules.HEADER_LINE.matcher(lines.get(i + 1)).matches()) {
                    i++;
                }
                continue;
            }

            if (EmailRules.DIVIDER_LINE.matcher(line).matches()) {
                continue;
            }

            body.add(line);
        }

        finish(newestFirst, address, name, body);

        Collections.reverse(newestFirst);
        return newestFirst;
    }

    /** Adds the message to the list unless its body is empty. */
    private static void finish(List<ThreadMessage> list, String address, String name, List<String> body) {
        String text = String.join("\n", body).strip();
        if (text.isBlank()) {
            return;   // e.g. a separator straight after another one
        }
        list.add(new ThreadMessage(address, name, isTeam(address), text));
    }

    /** True when the address belongs to the team's domain. */
    static boolean isTeam(String address) {
        return address != null
                && address.toLowerCase(Locale.ROOT).endsWith("@" + EmailRules.TEAM_DOMAIN);
    }

    /** The email address in a line: the one in <angle brackets> if there is one, else any bare address. Null if none. */
    static String addressIn(String line) {
        Matcher angle = EmailRules.ANGLE_ADDRESS.matcher(line);
        if (angle.find()) {
            return angle.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher bare = EmailRules.ADDRESS.matcher(line);
        if (bare.find()) {
            return bare.group().toLowerCase(Locale.ROOT);
        }
        return null;
    }

    /** "Daniel Okafor <d.okafor@...>" -> "Daniel Okafor". Null if there's no real name (just an address). */
    static String nameFromFromLine(String value) {
        int bracket = value.indexOf('<');
        String name = (bracket >= 0 ? value.substring(0, bracket) : value)
                .replace("\"", "")
                .strip();
        if (name.isBlank() || name.contains("@")) {
            return null;
        }
        return name;
    }

    /** "On Wed, Mar 4, 2026 at 9:41 AM Marcus Delgado <...> wrote:" -> "Marcus Delgado". Null if not found. */
    static String nameFromWroteLine(String line) {
        Matcher m = EmailRules.NAME_IN_WROTE_LINE.matcher(line);
        return m.find() ? nameFromFromLine(m.group(1)) : null;
    }
}