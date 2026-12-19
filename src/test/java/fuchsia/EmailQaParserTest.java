package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;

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

    /** Steps 1-3 on a sample: every message cleaned, oldest first. */
    private static List<String> cleanedThread(String file) throws IOException {
        List<ThreadMessage> messages = EmailQaParser.splitThread(EmailQaParser.readEmail(sample(file)));
        Set<String> names = EmailQaParser.collectNames(messages);
        return messages.stream().map(m -> EmailQaParser.clean(m.body(), names)).toList();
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

    // ---------- step 3: collectNames ----------

    @Test
    void collectNames_gmailSample_sendersPartsAndGreetings_butNotTheBusiness() throws IOException {
        List<ThreadMessage> messages = EmailQaParser.splitThread(
                EmailQaParser.readEmail(sample("sample-gmail-long-thread.eml")));

        // "Team Fuchsia" is a sender name but not a person; "Priya" only appears in a greeting
        assertEquals(Set.of("Marcus Delgado", "Marcus", "Delgado", "Priya"), EmailQaParser.collectNames(messages));
    }

    @Test
    void collectNames_outlookSample() throws IOException {
        List<ThreadMessage> messages = EmailQaParser.splitThread(
                EmailQaParser.readEmail(sample("sample-outlook-html-only.eml")));

        assertEquals(Set.of("Sofia Lindqvist", "Sofia", "Lindqvist", "Daniel Okafor", "Daniel", "Okafor"),
                EmailQaParser.collectNames(messages));
    }

    @Test
    void collectNames_greetingNameMustBeCapitalized() {
        List<ThreadMessage> messages = List.of(
                new ThreadMessage("a@example.com", null, false, "hi there,\nHello Annie,\nDear J,"));

        // "there" is lowercase (not a name); "J" is a single letter (too short)
        assertEquals(Set.of("Annie"), EmailQaParser.collectNames(messages));
    }

    // ---------- step 3: clean, with the samples ----------

    @Test
    void gmailSample_isCleanedToJustTheQuestionsAndAnswers() throws IOException {
        List<String> cleaned = cleanedThread("sample-gmail-long-thread.eml");

        assertEquals("""
                I bought the Arlo loafers last week (order [order number]) and I'm not sure they're right for me.
                What is your return window, and can I still return them if I've worn them around the house a couple of times?

                You can reach me at [phone] or [email] if that's easier.""", cleaned.get(0));
        assertEquals("""
                That's great, thank you. Two more questions:
                Can I exchange them for a different colour instead of returning them?
                And how long does exchange shipping usually take to Toronto?""", cleaned.get(2));
        assertEquals("""
                Yes, you can exchange for any colour in the same style at no extra cost. Just mention the colour you'd like in the return form.

                Exchange orders ship within 2 business days of us receiving your return, and delivery inside Ontario usually takes 3 to 5 business days after that.""",
                cleaned.get(3));
    }

    @Test
    void gmailSample_teamSignatureIsGone() throws IOException {
        String firstReply = cleanedThread("sample-gmail-long-thread.eml").get(1);

        assertTrue(firstReply.startsWith("Thanks for getting in touch! Our return window is 30 days"), firstReply);
        for (String leaked : List.of("Priya", "Team Fuchsia", "905", "team@fuchsiashoes.com", "Hi Marcus")) {
            assertFalse(firstReply.contains(leaked), leaked + " leaked into: " + firstReply);
        }
    }

    @Test
    void outlookSample_addressPostalCodeAndNamesAreRedacted() throws IOException {
        List<String> cleaned = cleanedThread("sample-outlook-html-only.eml");

        assertEquals("I have quite wide feet (EE) and I'm between a 7.5 and an 8 in most brands. "
                + "Which size should I order in the Mira ankle boot?", cleaned.get(0), "name-only signature line dropped");
        assertEquals("Sorry, one more thing – I live in Calgary ([address], [postal code]). "
                + "Do you ship to Canada, and how much does it cost?", cleaned.get(1), "sign-off cut the name and phone");
        assertTrue(cleaned.get(2).startsWith("For wide feet we recommend"), cleaned.get(2));
        assertFalse(cleaned.get(2).contains("Okafor"));
        assertFalse(cleaned.get(2).contains("Customer Care"), "title line went with the signature");
        assertEquals("Thank you so much [name], that's really helpful!", cleaned.get(3));
    }

    // ---------- step 3: clean, edge cases ----------

    @Test
    void greeting_isOnlyRemovedWhenItIsTheFirstLine() {
        assertEquals("Can I return these?", EmailQaParser.clean("\n\nHi Pat,\nCan I return these?", Set.of()));
        assertEquals("Question first\nHi again", EmailQaParser.clean("Question first\nHi again", Set.of()));
    }

    @Test
    void signOff_cutsEverythingBelow_butOnlyWhenItIsTheWholeLine() {
        String body = "Thank you for all of your support!\nWill they stretch?\n\nWarm regards,\nPat\n555-0100";

        assertEquals("Thank you for all of your support!\nWill they stretch?", EmailQaParser.clean(body, Set.of()));
    }

    @Test
    void phoneSignatureAndAttachmentPlaceholders_areDropped() {
        String body = "Will they stretch?\n\nSent from my iPhone\n<Some Person.png>";

        assertEquals("Will they stretch?", EmailQaParser.clean(body, Set.of()));
    }

    @Test
    void nameOnlyLines_areDropped_evenWithPunctuation() {
        String body = "Will they stretch?\nJenny\nPat Example.";

        assertEquals("Will they stretch?", EmailQaParser.clean(body, Set.of("Jenny", "Pat Example")));
    }

    @Test
    void runsOfBlankLines_collapseToOne() {
        assertEquals("one\n\ntwo", EmailQaParser.clean("one\n\n\n\n\ntwo", Set.of()));
    }

    @Test
    void bodyOfOnlyBlankLines_givesEmptyText() {
        assertEquals("", assertDoesNotThrow(() -> EmailQaParser.clean("\n\n   \n", Set.of())));
    }

    // ---------- step 3: redact ----------

    @Test
    void redact_replacesEachKindOfPersonalInfo() {
        assertEquals("write to [email]", EmailQaParser.redact("write to pat.example@example.com", Set.of()));
        assertEquals("call [phone] or [phone]", EmailQaParser.redact("call (416) 555-0182 or +1 905-555-0147", Set.of()));
        assertEquals("order [order number]", EmailQaParser.redact("order #FS-20431", Set.of()));
        assertEquals("at [address], [postal code]", EmailQaParser.redact("at 123 Maple Crescent SW, T2W 1A4", Set.of()));
    }

    @Test
    void redact_leavesOrdinaryNumbersAlone() {
        String text = "size 6.5, $15 CAD, 3 to 5 business days, orders over $150";

        assertEquals(text, EmailQaParser.redact(text, Set.of()));
    }

    @Test
    void redact_emailsGoFirst_soNamesInsideThemDoNotBreakThem() {
        assertEquals("[email]", EmailQaParser.redact("marcus.delgado@example.com", Set.of("Marcus", "Delgado")));
    }

    @Test
    void redact_fullNameBecomesOnePlaceholder_andCaseDoesNotMatter() {
        assertEquals("Thanks [name] and [name]!",
                EmailQaParser.redact("Thanks Marcus Delgado and marcus!", Set.of("Marcus Delgado", "Marcus", "Delgado")));
    }

    @Test
    void redact_onlyReplacesWholeWords() {
        assertEquals("our annual sale, [name]", EmailQaParser.redact("our annual sale, Ann", Set.of("Ann")));
    }

    // ---------- step 4: pairUp ----------

    private static ThreadMessage customer(String body) {
        return new ThreadMessage("pat@example.com", "Pat", false, body);
    }

    private static ThreadMessage team(String body) {
        return new ThreadMessage("team@fuchsiashoes.com", null, true, body);
    }

    @Test
    void pairUp_questionThenAnswer_isOnePair() {
        assertEquals(List.of(new QaPair("Q1", "A1")),
                EmailQaParser.pairUp(List.of(customer("Q1"), team("A1"))));
    }

    @Test
    void pairUp_backAndForth_givesOnePairPerExchange() {
        assertEquals(List.of(new QaPair("Q1", "A1"), new QaPair("Q2", "A2")),
                EmailQaParser.pairUp(List.of(customer("Q1"), team("A1"), customer("Q2"), team("A2"))));
    }

    @Test
    void pairUp_messagesInARow_areMergedWithABlankLine() {
        assertEquals(List.of(new QaPair("Q1\n\nQ1 again", "A1\n\nA1 more")),
                EmailQaParser.pairUp(List.of(customer("Q1"), customer("Q1 again"), team("A1"), team("A1 more"))));
    }

    @Test
    void pairUp_unansweredMessageAtTheEnd_isDropped() {
        assertEquals(List.of(new QaPair("Q1", "A1")),
                EmailQaParser.pairUp(List.of(customer("Q1"), team("A1"), customer("Will they stretch?"))));
    }

    @Test
    void pairUp_teamWritingFirst_isSkipped() {
        assertEquals(List.of(new QaPair("Q1", "A1")),
                EmailQaParser.pairUp(List.of(team("Your order shipped!"), customer("Q1"), team("A1"))));
    }

    @Test
    void pairUp_noTeamReplyAtAll_givesNoPairs() {
        assertTrue(EmailQaParser.pairUp(List.of(customer("Q1"), customer("Q2"))).isEmpty());
        assertTrue(EmailQaParser.pairUp(List.of()).isEmpty());
    }

    // ---------- parse: everything together ----------

    private static final QaParser PARSER = new EmailQaParser();

    @Test
    void parse_gmailSample_givesTwoCleanPairs() throws IOException {
        List<QaPair> pairs = PARSER.parse(sample("sample-gmail-long-thread.eml"));

        assertEquals(2, pairs.size());
        assertEquals("""
                I bought the Arlo loafers last week (order [order number]) and I'm not sure they're right for me.
                What is your return window, and can I still return them if I've worn them around the house a couple of times?

                You can reach me at [phone] or [email] if that's easier.""", pairs.get(0).question());
        assertEquals("Thanks for getting in touch! Our return window is 30 days from delivery. Shoes worn indoors "
                + "on a clean surface are fine to return as long as the soles show no outdoor wear and they come "
                + "back in the original box.", pairs.get(0).answer());
        assertTrue(pairs.get(1).question().startsWith("That's great, thank you. Two more questions:"));
        assertTrue(pairs.get(1).answer().startsWith("Yes, you can exchange for any colour"));
    }

    @Test
    void parse_outlookSample_mergesTheTwoOpeningQuestions_andDropsTheThankYou() throws IOException {
        List<QaPair> pairs = PARSER.parse(sample("sample-outlook-html-only.eml"));

        assertEquals(1, pairs.size());
        assertEquals("I have quite wide feet (EE) and I'm between a 7.5 and an 8 in most brands. "
                + "Which size should I order in the Mira ankle boot?\n\n"
                + "Sorry, one more thing – I live in Calgary ([address], [postal code]). "
                + "Do you ship to Canada, and how much does it cost?", pairs.get(0).question());
        assertTrue(pairs.get(0).answer().startsWith("For wide feet we recommend going up half a size"));
        assertTrue(pairs.get(0).answer().endsWith("orders over $150 ship free."));
    }

    @Test
    void parse_noPersonalDetailsSurviveInAnySample() throws IOException {
        List<String> secrets = List.of(
                "Marcus", "Delgado", "Priya", "Sofia", "Lindqvist", "Daniel", "Okafor",
                "@example", "@fuchsiashoes", "416", "905", "403", "555-", "FS-20431", "Maple", "T2W", "Team Fuchsia");

        for (String file : List.of("sample-gmail-long-thread.eml", "sample-outlook-html-only.eml")) {
            for (QaPair pair : PARSER.parse(sample(file))) {
                for (String secret : secrets) {
                    assertFalse(pair.question().contains(secret), secret + " leaked into a question in " + file);
                    assertFalse(pair.answer().contains(secret), secret + " leaked into an answer in " + file);
                }
            }
        }
    }

    @Test
    void parse_singleUnansweredEmail_givesNoPairs() {
        byte[] raw = bytes("""
                From: Pat Example <pat@example.com>
                Content-Type: text/plain; charset=utf-8

                Hi,
                Do you ship to Canada?
                Thanks,
                Pat
                """);

        assertTrue(PARSER.parse(raw).isEmpty());
    }

    @Test
    void parse_notAnEmail_throwsIllegalArgument_soTheActivityFailsWithoutRetries() {
        assertThrows(IllegalArgumentException.class, () -> PARSER.parse(bytes("just some notes, no headers")));
    }

    // ---------- contact forms ----------

    @Test
    void parse_contactFormThread_keepsOnlyTheCustomersOwnMessage() throws IOException {
        List<QaPair> pairs = PARSER.parse(sample("sample-contact-form-thread.eml"));

        assertEquals(1, pairs.size(), "form question + team reply; the customer's thank-you is unanswered");
        assertEquals("Hello, I see two charges on my credit card for my last order. I only bought one pair of boots.\n"
                + "Can you check whether I was billed twice? Thanks.", pairs.get(0).question());
        assertEquals("Thanks for reaching out. I checked order [order number] and there is only one completed "
                + "payment of $129.40.\nThe second line on your statement is a temporary authorization, and it "
                + "drops off within 3 to 5 business days.", pairs.get(0).answer());
    }

    @Test
    void parse_contactFormThread_leaksNoPersonalDetails() throws IOException {
        for (QaPair pair : PARSER.parse(sample("sample-contact-form-thread.eml"))) {
            for (String secret : List.of("Dana", "Whitfield", "Mira", "example.net", "613", "FS-31877",
                    "Country Code", "contact form", "spam filtering")) {
                assertFalse(pair.question().contains(secret), secret + " leaked into: " + pair.question());
                assertFalse(pair.answer().contains(secret), secret + " leaked into: " + pair.answer());
            }
        }
    }

    @Test
    void unwrapForm_takesTheSenderFromTheFormFields_andAlwaysCountsAsCustomer() {
        // Forwarded by the team, so the header says team@ - but it's still the customer's question
        ThreadMessage form = new ThreadMessage("team@fuchsiashoes.com", "Team Fuchsia", true, """
                You received a new message from your online store's contact form.
                *Name:*

                Pat Example

                *Email:*

                Pat@Example.com

                *Body:*

                Do you ship to Canada?
                Note: I'm in Ottawa.

                You can enable spam filtering for contact forms in online store preferences.""");

        ThreadMessage unwrapped = EmailQaParser.unwrapForm(form);

        assertEquals("pat@example.com", unwrapped.senderAddress());
        assertEquals("Pat Example", unwrapped.senderName());
        assertFalse(unwrapped.fromTeam());
        assertEquals("Do you ship to Canada?\nNote: I'm in Ottawa.", unwrapped.body(), "label-like lines in the message stay");
    }

    @Test
    void unwrapForm_leavesOrdinaryMessagesAlone() {
        ThreadMessage normal = new ThreadMessage("pat@example.com", "Pat", false, "Do you ship to Canada?");

        assertSame(normal, EmailQaParser.unwrapForm(normal));
    }

    @Test
    void nameFromWroteLine_skipsATimeZone() {
        assertEquals("Team Fuchsia", EmailQaParser.nameFromWroteLine(
                "On Monday, March 9, 2026 at 11:05:18 AM PST, Team Fuchsia <team@fuchsiashoes.com> wrote:"));
        assertEquals("Marcus Delgado", EmailQaParser.nameFromWroteLine(
                "On Wed, Mar 4, 2026 at 9:41 AM Marcus Delgado <marcus.delgado87@example.com> wrote:"));
    }

    @Test
    void collectNames_picksUpANameSignedAfterASignOff() {
        List<ThreadMessage> messages = List.of(
                new ThreadMessage("team@fuchsiashoes.com", null, true, "Sure thing.\n\nBest Regards,\nArshia\nTeam Fuchsia"));

        assertEquals(Set.of("Arshia"), EmailQaParser.collectNames(messages));
    }

    // ---------- ruleset fixes: HTML codes ----------

    @Test
    void html_namedAndNumericCodes_areDecoded() {
        assertEquals("7 \u2013 8, it\u2019s \u201Cwide\u201D\u2026",
                EmailQaParser.htmlToText("7 &ndash; 8, it&rsquo;s &ldquo;wide&rdquo;&hellip;"));
        assertEquals("\u2013 \u2013 '", EmailQaParser.htmlToText("&#8211; &#x2013; &#39;"));
    }

    @Test
    void html_unknownCodesAndPlainAmpersands_areLeftAlone() {
        assertEquals("&bogus; R&D; black & white", EmailQaParser.htmlToText("&bogus; R&D; black & white"));
    }

    // ---------- ruleset fixes: greetings ----------

    @Test
    void greeting_ofAnyCommonShape_isRemoved() {
        for (String greeting : List.of("Hi Marcus,", "hi mira,", "Hello", "Hello there!", "Good morning!",
                "Hi Fuchsia Team,", "Dear Sir or Madam,", "Hello, Mira", "Hi Anne-Marie")) {
            assertEquals("Do they stretch?", EmailQaParser.clean(greeting + "\nDo they stretch?", Set.of()), greeting);
        }
    }

    @Test
    void firstLineThatOnlyStartsLikeAGreeting_isKept() {
        for (String line : List.of("Hello I just received my order", "Hi do you ship to Canada",
                "Hey quick question about sizing")) {
            assertEquals(line + "\nThanks for any help with it.",
                    EmailQaParser.clean(line + "\nThanks for any help with it.", Set.of()));
        }
    }

    // ---------- ruleset fixes: sign-offs and phone signatures ----------

    @Test
    void newSignOffs_cutTheSignatureBelow() {
        for (String signOff : List.of("Very Respectfully,", "Respectfully,", "Thanks in advance!",
                "Many thanks in advance,", "Thank you in advance.", "Thank you so much!", "Have a lovely day,",
                "Have a great weekend!", "Wishing you a lovely day!")) {
            assertEquals("Do they stretch?",
                    EmailQaParser.clean("Do they stretch?\n\n" + signOff + "\nPat\nUnit 12", Set.of()), signOff);
        }
    }

    @Test
    void thankYouAsTheOpeningLine_doesNotDeleteTheMessage() {
        assertEquals("Can I also exchange them?",
                EmailQaParser.clean("Hi Mira,\n\nThank you!\n\nCan I also exchange them?\n\nThanks,\nPat", Set.of()));
    }

    @Test
    void messageThatIsOnlyAThankYou_isStillEmpty() {
        assertEquals("", EmailQaParser.clean("Thank you so much!\nPat", Set.of("Pat")));
    }

    @Test
    void otherPhoneSignatures_areDropped_withTheirLinks() {
        for (String signature : List.of("Sent from AOL on Android\n<https://aolapp.example.com/link?pid=1&c=US>",
                "Sent from Yahoo Mail for iPad <https://mail.example.com/ipad>",
                "Get Outlook for iOS<https://aka.example.com/ios>", "Sent from my Galaxy")) {
            assertEquals("Do they stretch?",
                    EmailQaParser.clean("Do they stretch?\n\n" + signature, Set.of()), signature);
        }
        assertEquals("Sent from Toronto last week", EmailQaParser.clean("Sent from Toronto last week", Set.of()),
                "an ordinary sentence is kept");
    }

    // ---------- ruleset fixes: redaction ----------

    @Test
    void redact_removesLinks_butKeepsThePunctuationAfterThem() {
        assertEquals("order [order number]\n",
                EmailQaParser.redact("order #772915604381\n<https://www.example.com/track/?trknbr=772915604381>", Set.of()));
        assertEquals("I used , then this: .",
                EmailQaParser.redact("I used https://example.com/a, then this: http://example.com/b?c=1.", Set.of()));
    }

    @Test
    void redact_cityWithAZipOrPostalCode_becomesOneAddress() {
        for (String line : List.of("Oakville, ON L6H 0Z9", "Millbrook, Oregon 97000", "Portland OR 97201-1234",
                "New York, NY 10001")) {
            assertEquals("[address]", EmailQaParser.redact(line, Set.of()), line);
        }
    }

    @Test
    void redact_cityWithoutACode_isKept() {
        String text = "Do you ship to Toronto, ON? I want the Starling Flat in US 10.";

        assertEquals(text, EmailQaParser.redact(text, Set.of()));
    }

    @Test
    void redact_cardDigits() {
        assertEquals("the card [card] was charged", EmailQaParser.redact("the card ending in 4417 was charged", Set.of()));
    }

    // ---------- ruleset fixes: names ----------

    @Test
    void collectNames_findsANameIntroducedInTheText() {
        List<ThreadMessage> messages = List.of(new ThreadMessage("sunny@example.org", null, false,
                "Hello, my name is Rosalind Featherstone.  I just received a lovely pair."));

        assertEquals(Set.of("Rosalind Featherstone", "Rosalind", "Featherstone"), EmailQaParser.collectNames(messages));
    }

    @Test
    void collectNames_findsHyphenatedSignatures() {
        List<ThreadMessage> messages = List.of(new ThreadMessage("corinne@example.net", null, false,
                "Can I get a refund?\n\nBest regards,\nCorinne Abernathy-Pryce"));

        assertEquals(Set.of("Corinne Abernathy-Pryce", "Corinne", "Abernathy-Pryce"),
                EmailQaParser.collectNames(messages));
    }

    // ---------- ruleset fixes: the forwarded samples ----------

    @Test
    void forwardedSamples_giveTheExpectedNumberOfPairs() throws IOException {
        assertEquals(2, PARSER.parse(sample("sample-fwd-aol-restock-followup.eml")).size());
        assertEquals(1, PARSER.parse(sample("sample-fwd-gmail-size-exchange.eml")).size());
        assertEquals(1, PARSER.parse(sample("sample-fwd-outlook-multi-question.eml")).size());
        assertEquals(1, PARSER.parse(sample("sample-fwd-samsung-return-label.eml")).size());
        assertEquals(1, PARSER.parse(sample("sample-fwd-yahoo-ipad-expedite.eml")).size());
        assertEquals(0, PARSER.parse(sample("sample-fwd-contact-form-no-reply.eml")).size(), "never answered");
        assertEquals(0, PARSER.parse(sample("sample-fwd-order-confirmation-question.eml")).size(), "never answered");
    }

    @Test
    void forwardedGmailSample_keepsTheOpeningSentence_andDropsTheTrackingLink() throws IOException {
        String question = PARSER.parse(sample("sample-fwd-gmail-size-exchange.eml")).get(0).question();

        assertTrue(question.startsWith("Hello I just received my order"), question);
        assertTrue(question.endsWith("Please advise how to do this."), question);
        assertFalse(question.contains("http"), question);
    }

    @Test
    void forwardedOutlookSample_endsAtTheLastQuestion() throws IOException {
        String question = PARSER.parse(sample("sample-fwd-outlook-multi-question.eml")).get(0).question();

        assertTrue(question.endsWith("- Can you gift wrap the order? It's a present for my sister."), question);
    }

    @Test
    void forwardedSamples_leakNoPersonalDetails() throws IOException {
        List<String> secrets = List.of("Corinne", "Abernathy", "Rosalind", "Featherstone", "sunnydaysgal", "Lena",
                "Vasquez", "Beatrice", "Lindqvist", "Anjali", "Mehra", "Mira", "Willowmere", "Oakville", "L6H",
                "555-0142", "772915604381", "48213", "48377", "@example", "http", "Sent from", "Team Fuchsia");

        for (String file : List.of("sample-fwd-aol-restock-followup.eml", "sample-fwd-gmail-size-exchange.eml",
                "sample-fwd-outlook-multi-question.eml", "sample-fwd-samsung-return-label.eml",
                "sample-fwd-yahoo-ipad-expedite.eml")) {
            for (QaPair pair : PARSER.parse(sample(file))) {
                for (String secret : secrets) {
                    assertFalse(pair.question().contains(secret), secret + " leaked into a question in " + file);
                    assertFalse(pair.answer().contains(secret), secret + " leaked into an answer in " + file);
                }
            }
        }
    }
}