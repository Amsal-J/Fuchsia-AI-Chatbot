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
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.Collections;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.Comparator;
import java.util.HashMap;
import java.util.regex.Pattern;

/** The real .eml parser: raw email bytes in, cleaned question/answer pairs out. */
public class EmailQaParser implements QaParser {

    /** What step 1 pulls out of the raw file: who sent the newest message, and the whole thread as plain text. */
    record Email(String fromAddress, String fromName, String text) {
    }

    @Override
    public List<QaPair> parse(byte[] content) {
        Email email = readEmail(content);
        List<ThreadMessage> messages = splitThread(email).stream().map(EmailQaParser::unwrapForm).toList();
        Set<String> names = collectNames(messages);
        List<ThreadMessage> cleanedMessages = new ArrayList<>();
        for (ThreadMessage message : messages) {
            String body = clean(message.body(), names);
            if (body.isBlank()) {
                continue;
            }
            cleanedMessages.add(new ThreadMessage(message.senderAddress(), message.senderName(), message.fromTeam(), body));
        }
        return pairUp(cleanedMessages);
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

            text = text.replace("\r\n", "\n") // clean up certain text features into one consistent format for all email files
                    .replace('\u00A0', ' ')
                    .replace('\u202F', ' ')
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
        String text = html
                .replaceAll("(?is)<(head|style|script)[^>]*>.*?</\\1>", "") // drop blocks whose text isn't message content
                .replaceAll("(?i)<br\\s*/?>", "\n") // line breaks
                .replaceAll("(?i)</(p|div|tr|li|h[1-6])>", "\n") // end of a block = new line
                .replaceAll("(?i)<hr[^>]*>", "\n") // Outlook's divider between messages
                .replaceAll("<[^>]+>", ""); // every other tag
        return decodeEntities(text);
    }

    /** "&ndash;" -> "–", "&#39;" -> "'". One pass, so "&amp;lt;" stays "&lt;". Unknown ones are left alone. */
    static String decodeEntities(String text) {
        return EmailRules.HTML_ENTITY.matcher(text).replaceAll(match -> {
            String entity = match.group(1).toLowerCase(Locale.ROOT);
            String decoded;
            if (entity.startsWith("#")) {
                int code = entity.startsWith("#x")
                        ? Integer.parseInt(entity.substring(2), 16)
                        : Integer.parseInt(entity.substring(1));
                decoded = Character.toString(code);
            } else {
                decoded = EmailRules.NAMED_ENTITIES.getOrDefault(entity, match.group());
            }
            return Matcher.quoteReplacement(decoded);
        });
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

    // ---------- step 2b: contact-form emails ----------

    /**
     * A store contact-form message becomes just the customer's own text (the Body field), sent by the
     * email and name typed into the form, and always counted as a customer. Other messages pass through.
     */
    static ThreadMessage unwrapForm(ThreadMessage message) {
        List<String> lines = message.body().lines().toList();
        int intro = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (EmailRules.FORM_INTRO_LINE.matcher(lines.get(i).strip()).matches()) {
                intro = i;
                break;
            }
        }
        if (intro < 0) {
            return message;   // not a form
        }

        Map<String, String> fields = new HashMap<>();
        List<String> body = new ArrayList<>();
        String currentField = null;
        boolean inBody = false;

        for (String line : lines.subList(intro + 1, lines.size())) {
            String s = line.strip();
            if (EmailRules.FORM_FOOTER_LINE.matcher(s).matches()) {
                break;
            }
            if (inBody) {
                body.add(line);   // once the message starts, keep every line (even ones like "Note:")
                continue;
            }
            Matcher label = EmailRules.FORM_FIELD_LINE.matcher(s);
            if (label.matches()) {
                String name = label.group(1).strip().toLowerCase(Locale.ROOT);
                if (EmailRules.FORM_BODY_LABELS.contains(name)) {
                    inBody = true;
                } else {
                    currentField = name;
                }
                continue;
            }
            if (currentField != null && !s.isBlank()) {
                fields.merge(currentField, s, (a, b) -> a + " " + b);
            }
        }

        String formEmail = fields.get("email");
        String formName = fields.get("name");
        return new ThreadMessage(
                formEmail != null ? formEmail.toLowerCase(Locale.ROOT) : message.senderAddress(),
                formName != null ? formName : message.senderName(),
                false,
                String.join("\n", body).strip());
    }

    // ---------- step 3: clean each message ----------

    /** Every personal name in the thread: sender names, each part of them, and names in greetings. */
    static Set<String> collectNames(List<ThreadMessage> messages) {
        Set<String> found = new HashSet<>();

        for (ThreadMessage message : messages) {
            if (message.senderName() != null) {
                found.add(message.senderName());
            }
            for (String line : message.body().lines().toList()) {
                Matcher greeting = EmailRules.GREETING_NAME.matcher(line.strip());
                if (greeting.find()) {
                    found.add(greeting.group(1));
                }
            }

            Matcher introduced = EmailRules.INTRODUCED_NAME.matcher(message.body());
            while (introduced.find()) {
                found.add(introduced.group(1));
            }

            // The first line after a sign-off is usually the writer's name ("Best Regards," / "Arshia")
            List<String> lines = message.body().lines().map(String::strip).toList();
            for (int i = 0; i < lines.size(); i++) {
                if (EmailRules.SIGN_OFF_LINE.matcher(lines.get(i)).matches()) {
                    lines.stream().skip(i + 1).filter(l -> !l.isBlank()).findFirst()
                            .filter(next -> EmailRules.SIGNATURE_NAME.matcher(next).matches())
                            .ifPresent(found::add);
                }
            }
        }

        Set<String> names = new HashSet<>();
        for (String name : found) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!EmailRules.NOT_NAMES.contains(lower) && !lower.equals("team fuchsia")) {
                names.add(name);
            }
            for (String part : name.split("\\s+")) {
                if (part.length() > 1
                        && !EmailRules.NOT_NAMES.contains(part.toLowerCase(Locale.ROOT))) {
                    names.add(part);
                }
            }
        }
        return names;
    }

    /** Greeting, sign-off, signature and junk lines removed; personal info replaced with placeholders. */
    static String clean(String body, Set<String> names) {
        List<String> lines = new ArrayList<>(List.of(body.split("\n")));

        while (!lines.isEmpty() && lines.get(0).isBlank()) {
            lines.remove(0);
        }
        if (!lines.isEmpty() && EmailRules.GREETING_LINE.matcher(lines.get(0).strip()).matches()) {
            lines.remove(0);
        }

        List<String> kept = new ArrayList<>();
        for (String line : lines) {
            String s = line.strip();

            if (EmailRules.SIGN_OFF_LINE.matcher(s).matches()) {
                if (kept.stream().allMatch(String::isBlank)) {
                    continue; // "Thank you!" as an opening line: the real message is still below it
                }
                break;
            }
            if (EmailRules.SENT_FROM_LINE.matcher(s).matches() || EmailRules.ATTACHMENT_LINE.matcher(s).matches()) {
                continue;
            }
            if (isOnlyAName(s, names)) {
                continue;
            }
            kept.add(line.stripTrailing());
        }

        String joined = String.join("\n", kept);
        String redacted = redact(joined, names);

        return redacted.replaceAll("\\n{3,}", "\n\n").strip();
    }

    /** True if the line is just a name, ignoring case and trailing punctuation: "Jenny", "Sofia Lindqvist." */
    static boolean isOnlyAName(String line, Set<String> names) {
        String bare = line.replaceAll("[.,!]+$", "").strip();
        for (String name : names) {
            if (name.equalsIgnoreCase(bare)) {
                return true;
            }
        }
        return false;
    }

    /** Swaps personal info for placeholders. Order matters: emails first, names last. */
    static String redact(String text, Set<String> names) {
        text = EmailRules.LINK.matcher(text).replaceAll("");
        text = EmailRules.ADDRESS.matcher(text).replaceAll("[email]");
        text = EmailRules.STREET_ADDRESS.matcher(text).replaceAll("[address]");
        text = EmailRules.CITY_LINE.matcher(text).replaceAll("[address]");
        text = EmailRules.CARD_ENDING.matcher(text).replaceAll("[card]");
        text = EmailRules.POSTAL_CODE.matcher(text).replaceAll("[postal code]");
        text = EmailRules.ORDER_NUMBER.matcher(text).replaceAll("[order number]");
        text = EmailRules.PHONE.matcher(text).replaceAll("[phone]");

        // Longest first, so "Marcus Delgado" becomes one [name] instead of "[name] [name]"
        List<String> longestFirst = new ArrayList<>(names);
        longestFirst.sort(Comparator.comparingInt(String::length).reversed());
        for (String name : longestFirst) {
            text = Pattern.compile("\\b" + Pattern.quote(name) + "\\b", Pattern.CASE_INSENSITIVE)
                    .matcher(text)
                    .replaceAll("[name]");
        }
        return text;
    }

    // ---------- step 4: pair questions with answers ----------

    /** Customer message(s) followed by team reply(ies) = one pair. Unanswered messages at the end are dropped. */
    static List<QaPair> pairUp(List<ThreadMessage> messages) {
        List<QaPair> pairs = new ArrayList<>();
        List<String> question = new ArrayList<>();
        List<String> answer = new ArrayList<>();

        for (ThreadMessage message : messages) {
            if (!message.fromTeam()) {
                if (!answer.isEmpty()) {
                    emitPair(pairs, question, answer);
                    question.clear();
                    answer.clear();
                }
                question.add(message.body());
            } else if (!question.isEmpty()) {
                answer.add(message.body());
            }
        }

        emitPair(pairs, question, answer);
        return pairs;
    }

    /** Adds the pair, but only if it has both a question and an answer. Merged messages are separated by a blank line. */
    private static void emitPair(List<QaPair> pairs, List<String> question, List<String> answer) {
        if (!question.isEmpty() && !answer.isEmpty()) {
            pairs.add(new QaPair(String.join("\n\n", question), String.join("\n\n", answer)));
        }
    }
}