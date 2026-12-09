/**
 * Pack registry (ADR-0033): installed pack versions, catalogue enumeration, advisories and tenant
 * entitlements. Pack content is platform data; writes happen only through the audited operator
 * command (no HTTP endpoint until the admin listener exists).
 */
package com.psc.core.packregistry;
