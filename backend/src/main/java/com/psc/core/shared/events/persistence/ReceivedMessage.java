package com.psc.core.shared.events.persistence;

import java.util.UUID;

/** A message leased from a queue: the row's tenant and type, its envelope and the lease receipt. */
public record ReceivedMessage(
    UUID messageId,
    UUID tenantId,
    String eventType,
    String envelope,
    UUID receipt,
    int receiveCount) {}
