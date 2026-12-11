package fuchsia;

import java.util.List;

/** Turns one uploaded document into question/answer pairs, with customer details already removed. */
public interface QaParser {
    /**
     * @param content the raw file, exactly as stored in documents.content
     * @return every question/answer pair found (an empty list is fine)
     * @throws IllegalArgumentException if the file can't be read as an email at all
     */
    List<QaPair> parse(byte[] content);
}