package com.psc.core.testing.internal;

/** What people read when a test may not start. */
final class Obstacles {

  private Obstacles() {}

  static String message(String obstacle) {
    return switch (obstacle) {
      case "off" -> "Security testing is switched off";
      case "assessment_closed" -> "The assessment version is closed";
      case "not_permitted" -> "The test plan is not permitted";
      case "outside_window" -> "The test may run only within the time window of the plan";
      case "not_needed" -> "The assessment does not need this test any more";
      case "blocked" -> "The test is marked as blocked";
      case "proof_missing" -> "Control over the target is not proven, or the proof is too old";
      case "access_ended" -> "You may not start tests for this product";
      case "image_missing" -> "The program for this test is not on this machine";
      default -> "The test cannot start now";
    };
  }
}
