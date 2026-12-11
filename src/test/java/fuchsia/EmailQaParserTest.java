package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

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
}