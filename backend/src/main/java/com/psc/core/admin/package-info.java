/**
 * Admin listener operations (ADR-0034 §5): two-person admin requests (pack install and withdrawal,
 * tenant provisioning, IdP domain changes, operator credential resets) and single-operator pack
 * actions, for authenticated platform operators with step-up. All persistence goes through the
 * {@code psc_admin} role. Classes under {@code internal} are private.
 */
package com.psc.core.admin;
