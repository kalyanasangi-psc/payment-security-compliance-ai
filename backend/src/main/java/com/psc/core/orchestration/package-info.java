/**
 * Assessments Core leads (ADR-0025 amendment 9): after each decision of a person Core itself starts
 * the next AI run, asks for the planned evidence and takes the next step, in the name of whoever
 * switched this on. Off by default. It only calls what people call too, with the same conditions,
 * rights and limits; scope, "not applicable", test permission, critical results, acceptance and
 * completion stay with people, so here it waits. The AI decides no step.
 */
package com.psc.core.orchestration;
