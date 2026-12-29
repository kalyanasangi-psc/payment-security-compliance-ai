/**
 * Connections to a customer's systems and the collection of evidence through them (M6, ADR-0023
 * amendment 2): what is connected, what is read how often, and the jobs the collector service does.
 * This module never talks to those systems itself. What a job returns becomes evidence through
 * {@link com.psc.core.evidence.CollectedEvidence}.
 */
package com.psc.core.connections;
