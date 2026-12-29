package com.psc.core.notification;

import com.psc.core.identityaccess.Members.Member;
import com.psc.core.shared.events.EventEnvelope;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Implemented by the module that owns a kind of subject. Both methods run in a transaction of the
 * subject's tenant. {@link #notices} runs without a signed-in person, so an implementation never
 * asks the tenant context who is asking.
 */
public interface NoticeSource {

  /** The subject kinds of the domain events this source answers for. */
  Set<String> subjectKinds();

  /**
   * Who is to be told what, from the subject's current state; the event only says where to look.
   * Nobody is told about what they did themselves. {@link #current} is asked about every notice
   * before it is written, so a recipient without access is left out there.
   */
  List<Notice> notices(EventEnvelope event);

  /**
   * Of these subjects, those the member may open at this moment and that the notice still concerns
   * them with: a decision made by somebody else, or a measure given to another person, does not.
   */
  Set<UUID> current(Member member, NoticeKind kind, Set<UUID> subjectIds);

  /**
   * @param assessmentId the assessment to open, with its product, or both null
   * @param requirementId the one requirement concerned, or null
   */
  record Notice(
      UUID recipient,
      NoticeKind kind,
      UUID subjectId,
      UUID assessmentId,
      UUID productId,
      String requirementId) {}
}
