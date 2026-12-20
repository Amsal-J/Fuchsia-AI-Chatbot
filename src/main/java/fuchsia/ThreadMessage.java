package fuchsia;

/** One message from an email thread. Name can be null; fromTeam is decided by the address's domain. */
record ThreadMessage(String senderAddress, String senderName, boolean fromTeam, String body) {}