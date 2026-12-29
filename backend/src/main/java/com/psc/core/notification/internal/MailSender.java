package com.psc.core.notification.internal;

import java.io.IOException;

/**
 * Hands a finished email over for delivery. The only implementation writes files on a developer's
 * machine; a real one comes with the AWS deployment (milestone M8) and is a new way out for data,
 * so it needs its own approval.
 */
interface MailSender {

  /** Throws when the email was not taken over; it is then tried again later. */
  void send(Message message) throws IOException;

  /** {@code id} stays the same when an email is tried again. */
  record Message(String id, String to, String subject, String body) {

    @Override
    public String toString() {
      return "Message[" + id + "]"; // never the address
    }
  }
}
