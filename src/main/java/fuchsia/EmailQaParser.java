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
import java.util.List;
import java.util.Properties;

import org.w3c.dom.Text;

import java.util.Locale;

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

    
}