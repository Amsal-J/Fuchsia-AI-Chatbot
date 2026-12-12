package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import java.util.List;

/**
 * The .eml parser, one step at a time. Real customer emails never go in here:
 * all samples are made up.
 */
class EmailQaParserTest {

    // ---------- helpers ----------

    /** Reads a sample from src/test/resources/emails/. */
    private static byte[] sample(String name) throws IOException {
        try (InputStream in = EmailQaParserTest.class.getResourceAsStream("/emails/" + name)) {
            assertNotNull(in, "missing test file src/test/resources/emails/" + name);
            return in.readAllBytes();
        }
    }

    private static byte[] bytes(String raw) {
        return raw.getBytes(StandardCharsets.UTF_8);
    }

    private static EmailQaParser.Email read(String raw) {
        return EmailQaParser.readEmail(bytes(raw));
    }

    private static List<ThreadMessage> split(String name, byte[] raw) {
        return EmailQaParser.splitThread(EmailQaParser.readEmail(raw));
    }

    /** Splits plain text as if it came from an email sent by `fromAddress`. */
    private static List<ThreadMessage> splitText(String fromAddress, String text) {
        return EmailQaParser.splitThread(new EmailQaParser.Email(fromAddress, null, text));
    }

    private static List<String> senders(List<ThreadMessage> messages) {
        return messages.stream().map(ThreadMessage::senderAddress).toList();
    }

    private static List<Boolean> teamFlags(List<ThreadMessage> messages) {
        return messages.stream().map(ThreadMessage::fromTeam).toList();
    }

    // ---------- step 1: readEmail, with the samples ----------

    @Test
    void gmailSample_givesTheNewestSender_andPrefersThePlainText() throws IOException {
        EmailQaParser.Email email = EmailQaParser.readEmail(sample("sample-gmail-long-thread.eml"));

        assertEquals("team@fuchsiashoes.com", email.fromAddress());
        assertEquals("Team Fuchsia", email.fromName());
        assertTrue(email.text().startsWith("Hi Marcus,"), email.text());
        assertFalse(email.text().contains("<div"), "the plain-text part should win over the HTML one");
    }

    @Test
    void gmailSample_isDecoded_andKeepsTheWholeQuotedThread() throws IOException {
        String text = EmailQaParser.readEmail(sample("sample-gmail-long-thread.eml")).text();

        // In the raw file this sentence is split by a quoted-printable "=" line break
        assertTrue(text.contains("Exchange orders ship within 2 business days"), text);
        assertTrue(text.contains("> > Thanks for getting in touch!"), "2nd-level quote kept");
        assertTrue(text.contains("> > > I bought the Arlo loafers"), "3rd-level quote kept");
        assertFalse(text.contains("\r"), "line endings tidied to \\n");
    }

    @Test
    void outlookHtmlOnlySample_fallsBackToReadableText() throws IOException {
        EmailQaParser.Email email = EmailQaParser.readEmail(sample("sample-outlook-html-only.eml"));

        assertEquals("s.lindqvist@example.org", email.fromAddress());
        assertEquals("Sofia Lindqvist", email.fromName());
        String text = email.text();
        assertTrue(text.contains("Thank you so much Daniel, that's really helpful!"), text);
        assertTrue(text.contains("From: Daniel Okafor <d.okafor@fuchsiashoes.com>"), "Outlook header block readable");
        assertTrue(text.contains("Customer Care & Sizing, Fuchsia Shoes"), "&amp; decoded");
        assertFalse(text.contains("<p>"), "tags removed");
    }

    // ---------- step 1: readEmail, edge cases ----------

    @Test
    void addressIsLowercased_andAMissingDisplayNameIsNull() {
        EmailQaParser.Email email = read("""
                From: Team@FuchsiaShoes.COM
                Subject: hi
                Content-Type: text/plain; charset=utf-8

                Hello
                """);

        assertEquals("team@fuchsiashoes.com", email.fromAddress());
        assertNull(email.fromName());
    }

    @Test
    void oddCharacters_areTidied() {
        // Windows line endings, a non-breaking space (=C2=A0) and an invisible BOM
        // (=EF=BB=BF)
        EmailQaParser.Email email = read(
                "From: test.sender@example.com\r\n"
                        + "Content-Type: text/plain; charset=utf-8\r\n"
                        + "Content-Transfer-Encoding: quoted-printable\r\n"
                        + "\r\n"
                        + "Hello=C2=A0there\r\n"
                        + "=EF=BB=BFsecond line\r\n");

        assertEquals("Hello there\nsecond line\n", email.text());
    }

    @Test
    void plainTextIsFound_insideNestedParts_andAttachmentsAreIgnored() {
        EmailQaParser.Email email = read("""
                From: Test Sender <test.sender@example.com>
                MIME-Version: 1.0
                Content-Type: multipart/mixed; boundary="outer"

                --outer
                Content-Type: multipart/alternative; boundary="inner"

                --inner
                Content-Type: text/plain; charset=utf-8

                plain body
                --inner
                Content-Type: text/html; charset=utf-8

                <p>html body</p>
                --inner--

                --outer
                Content-Type: image/png
                Content-Transfer-Encoding: base64

                iVBORw0KGgo=
                --outer--
                """);

        assertTrue(email.text().contains("plain body"), email.text());
        assertFalse(email.text().contains("html body"));
    }

    @Test
    void fileThatIsNotAnEmail_isRejected() {
        byte[] png = { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 0x0D };

        assertThrows(IllegalArgumentException.class, () -> EmailQaParser.readEmail(png));
        assertThrows(IllegalArgumentException.class,
                () -> EmailQaParser.readEmail(bytes("just some notes, no headers")));
        assertThrows(IllegalArgumentException.class, () -> EmailQaParser.readEmail(new byte[0]));
    }

    @Test
    void emailWithOnlyAnAttachment_isRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> read("""
                From: test.sender@example.com
                MIME-Version: 1.0
                Content-Type: multipart/mixed; boundary="outer"

                --outer
                Content-Type: image/png
                Content-Transfer-Encoding: base64

                iVBORw0KGgo=
                --outer--
                """));

        assertTrue(e.getMessage().contains("No readable text"), e.getMessage());
    }

    // ---------- step 1: htmlToText ----------

    @Test
    void html_lineBreaksAndBlocks_becomeNewLines() {
        assertEquals("one\ntwo\nthree\n", EmailQaParser.htmlToText("one<br>two<BR/><p>three</p>"));
    }

    @Test
    void html_headAndStyleBlocks_areDroppedWhole() {
        String html = "<html><head><title>x</title></head><style>\np { font-family: arial; }\n</style><p>Hi</p></html>";

        assertEquals("Hi\n", EmailQaParser.htmlToText(html));
    }

    @Test
    void html_commonEntities_areDecoded() {
        assertEquals("a b <c> \"d\" it's & more",
                EmailQaParser.htmlToText("a&nbsp;b &lt;c&gt; &quot;d&quot; it&#39;s &amp; more"));
    }

    @Test
    void html_ampersandIsDecodedLast() {
        // "&amp;lt;" is the text "&lt;", not "<"
        assertEquals("&lt;", EmailQaParser.htmlToText("&amp;lt;"));
    }

    // ---------- step 2: splitThread, with the samples ----------

    @Test
    void gmailSample_splitsIntoFourMessages_oldestFirst() throws IOException {
        List<ThreadMessage> messages = split("gmail", sample("sample-gmail-long-thread.eml"));

        assertEquals(List.of("marcus.delgado87@example.com", "team@fuchsiashoes.com",
                "marcus.delgado87@example.com", "team@fuchsiashoes.com"), senders(messages));
        assertEquals(List.of(false, true, false, true), teamFlags(messages));
        assertEquals("Marcus Delgado", messages.get(0).senderName(), "name from the wrapped wrote: line");
        assertEquals("Team Fuchsia", messages.get(1).senderName());
    }

    @Test
    void gmailSample_bodiesHaveNoQuoteMarkersOrSeparators() throws IOException {
        List<ThreadMessage> messages = split("gmail", sample("sample-gmail-long-thread.eml"));

        assertTrue(messages.get(0).body().startsWith("Hello,"), messages.get(0).body());
        assertTrue(messages.get(0).body().endsWith("Sent from my Android"));
        assertTrue(messages.get(3).body().startsWith("Hi Marcus,\n\nYes, you can exchange"));
        for (ThreadMessage m : messages) {
            assertFalse(m.body().contains("wrote:"), "separator leaked into: " + m.body());
            assertFalse(m.body().lines().anyMatch(line -> line.startsWith(">")), "quote marker left in: " + m.body());
        }
    }

    @Test
    void outlookSample_splitsOnHeaderBlocks_andSpotsTheTeamByDomain() throws IOException {
        List<ThreadMessage> messages = split("outlook", sample("sample-outlook-html-only.eml"));

        assertEquals(List.of("s.lindqvist@example.org", "s.lindqvist@example.org",
                "d.okafor@fuchsiashoes.com", "s.lindqvist@example.org"), senders(messages));
        assertEquals(List.of(false, false, true, false), teamFlags(messages));
        assertEquals("Daniel Okafor", messages.get(2).senderName());
        assertTrue(messages.get(2).body().startsWith("Dear Sofia,"), messages.get(2).body());
        assertTrue(messages.get(0).body().startsWith("Hello,\nI have quite wide feet"), messages.get(0).body());
    }

    @Test
    void outlookSample_headerLinesAreSkipped() throws IOException {
        for (ThreadMessage m : split("outlook", sample("sample-outlook-html-only.eml"))) {
            assertFalse(m.body().contains("Sent:"), "header leaked into: " + m.body());
            assertFalse(m.body().contains("Subject:"), "header leaked into: " + m.body());
            assertFalse(m.body().startsWith("From:"), "header leaked into: " + m.body());
        }
    }

    // ---------- step 2: splitThread, edge cases ----------

    @Test
    void emailWithNoReplies_isOneMessageFromTheHeaderSender() {
        List<ThreadMessage> messages = splitText("customer@example.com", "Do you ship to Canada?\n\nThanks");

        assertEquals(1, messages.size());
        assertEquals("customer@example.com", messages.get(0).senderAddress());
        assertFalse(messages.get(0).fromTeam());
        assertEquals("Do you ship to Canada?\n\nThanks", messages.get(0).body());
    }

    @Test
    void wrappedWroteLine_isJoined_andNeverEndsUpInABody() {
        List<ThreadMessage> messages = splitText("team@fuchsiashoes.com", """
                Yes we do.

                On Mon, Mar 2, 2026 at 10:14 AM Pat Example <pat@example.com>
                wrote:

                > Do you ship to Canada?
                """);

        assertEquals(List.of("pat@example.com", "team@fuchsiashoes.com"), senders(messages));
        assertEquals("Do you ship to Canada?", messages.get(0).body());
        assertEquals("Pat Example", messages.get(0).senderName());
        assertEquals("Yes we do.", messages.get(1).body());
    }

    @Test
    void wroteLineWithAQuotedAddress_givesNoName() {
        // The iPhone style: On <date>, "team@..." <team@...> wrote:
        List<ThreadMessage> messages = splitText("customer@example.com", """
                Thanks!

                > On May 14, 2020, at 4:17 AM, "team@fuchsiashoes.com" <team@fuchsiashoes.com> wrote:
                > We ship worldwide.
                """);

        assertEquals("team@fuchsiashoes.com", messages.get(0).senderAddress());
        assertNull(messages.get(0).senderName());
        assertTrue(messages.get(0).fromTeam());
    }

    @Test
    void originalMessageMarker_andHeaderBlock_startANewMessage() {
        List<ThreadMessage> messages = splitText("team@fuchsiashoes.com", """
                We can do that.

                Original Message:
                From: Pat Example <pat@example.com>
                Date: Wed, May 13, 2020 at 8:31 PM
                Subject: My purchase.
                To: <team@fuchsiashoes.com>

                Can I exchange my order?
                """);

        assertEquals(List.of("pat@example.com", "team@fuchsiashoes.com"), senders(messages));
        assertEquals("Can I exchange my order?", messages.get(0).body());
        assertEquals("We can do that.", messages.get(1).body(), "the marker line is dropped");
    }

    @Test
    void fromInTheMiddleOfASentence_doesNotSplit() {
        // Not followed by a Sent:/Date: line, so it's just text
        List<ThreadMessage> messages = splitText("customer@example.com", """
                From: my experience, sizes run small.
                Should I go up half a size?
                """);

        assertEquals(1, messages.size());
        assertTrue(messages.get(0).body().startsWith("From: my experience"));
    }

    @Test
    void headerBlockAtTheVeryEnd_doesNotCrash() {
        List<ThreadMessage> messages = assertDoesNotThrow(() -> splitText("team@fuchsiashoes.com", """
                Sure thing.

                From: Pat Example <pat@example.com>
                Sent: Friday, March 6, 2026 2:17 PM
                Subject: Hi"""));

        assertEquals(1, messages.size(), "the header block has no body, so it's dropped");
        assertEquals("Sure thing.", messages.get(0).body());
    }

    @Test
    void dividerLines_areDropped() {
        List<ThreadMessage> messages = splitText("customer@example.com", """
                Hello
                ________________________________
                -----Original Message-----
                there
                """);

        assertEquals("Hello\nthere", messages.get(0).body());
    }

    // ---------- step 2: small helpers ----------

    @Test
    void isTeam_matchesTheDomainExactly() {
        assertTrue(EmailQaParser.isTeam("team@fuchsiashoes.com"));
        assertTrue(EmailQaParser.isTeam("D.Okafor@FuchsiaShoes.com"), "case doesn't matter");
        assertFalse(EmailQaParser.isTeam("someone@notfuchsiashoes.com"), "the @ is part of the check");
        assertFalse(EmailQaParser.isTeam("fuchsiashoes.com@example.com"));
        assertFalse(EmailQaParser.isTeam(null));
    }

    @Test
    void addressIn_prefersTheAngleBracketAddress() {
        assertEquals("real@example.com", EmailQaParser.addressIn("\"shown@example.com\" <Real@Example.com>"));
        assertEquals("bare@example.com", EmailQaParser.addressIn("write to bare@example.com please"));
        assertNull(EmailQaParser.addressIn("no address here"));
    }

    @Test
    void nameFromFromLine_keepsOnlyARealName() {
        assertEquals("Daniel Okafor", EmailQaParser.nameFromFromLine("Daniel Okafor <d.okafor@fuchsiashoes.com>"));
        assertEquals("Pat Example", EmailQaParser.nameFromFromLine("\"Pat Example\" <pat@example.com>"));
        assertEquals("Pat Example", EmailQaParser.nameFromFromLine("Pat Example"));
        assertNull(EmailQaParser.nameFromFromLine("<pat@example.com>"));
        assertNull(EmailQaParser.nameFromFromLine("\"team@fuchsiashoes.com\" <team@fuchsiashoes.com>"));
    }
}