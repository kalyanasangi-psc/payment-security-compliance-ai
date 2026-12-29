package com.psc.core.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.notification.NoticeKind;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** The fixed texts, and what never gets into them. */
class NoticeTextsTest {

  private static final String LINK = "https://portal.example.test/notifications";
  // The published test card number, put together so that no scanner takes it for a real one.
  private static final String CARD = "4111 1111 " + "1111 1111";

  @Test
  void aNoticeNamesAtMostTheRequirement() {
    for (NoticeKind kind : NoticeKind.values()) {
      assertThat(NoticeTexts.notice(kind, null)).isEqualTo(kind.text());
      assertThat(NoticeTexts.notice(kind, "1.2.3")).isEqualTo(kind.text() + " (requirement 1.2.3)");
      assertThat(NoticeTexts.notice(kind, CARD)).isEqualTo(kind.text());
    }
  }

  @Test
  void anEmailNamesOnlyTheCompanyAndThePortal() {
    for (NoticeKind kind : NoticeKind.values()) {
      NoticeTexts.Email email = NoticeTexts.email(kind, "Example Pay", LINK);
      assertThat(email.subject()).isEqualTo(kind.text());
      assertThat(email.body()).contains("Company: Example Pay\n").contains(LINK);
      assertThat(email.body().split("http", -1)).as("one link").hasSize(2);
    }
  }

  @Test
  void aCompanyNameCannotAddLinesOrCardNumbers() {
    NoticeTexts.Email lines =
        NoticeTexts.email(NoticeKind.DUE_SOON, "Example\r\nBcc: x\nPay", LINK);
    assertThat(lines.body()).contains("Company: Example  Bcc: x Pay\n");
    assertThat(lines.subject()).doesNotContain("Example");
    NoticeTexts.Email card = NoticeTexts.email(NoticeKind.DUE_SOON, "Pay " + CARD, LINK);
    NoticeTexts.Email turned = NoticeTexts.email(NoticeKind.DUE_SOON, "A\u202eB\u2028C", LINK);
    assertThat(turned.body()).contains("Company: A B C\n");
    for (String address :
        List.of("Visit evil.example", "http://x", "a@b", "A\r\nBcc: x@example.test")) {
      assertThat(NoticeTexts.email(NoticeKind.DUE_SOON, address, LINK).body())
          .contains("Company: your company\n");
    }
    assertThat(card.body()).doesNotContain("4111").contains("Company: your company\n");
  }

  @Test
  void coreDoesNotStartWithEmailButNoSender() {
    MockEnvironment test = new MockEnvironment();
    test.setActiveProfiles("test");
    MockEnvironment live = new MockEnvironment();
    String plain = "http://portal.example.test/";
    new EmailDelivery(null, Optional.of(m -> {}), test, true, plain);
    new EmailDelivery(null, Optional.of(m -> {}), live, true, LINK);
    assertThatThrownBy(() -> new EmailDelivery(null, Optional.of(m -> {}), live, true, plain))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new EmailDelivery(null, Optional.empty(), test, true, LINK))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new EmailDelivery(null, Optional.of(m -> {}), test, true, "/"))
        .isInstanceOf(IllegalStateException.class);
    new EmailDelivery(null, Optional.empty(), live, false, "/").deliver();
  }
}
