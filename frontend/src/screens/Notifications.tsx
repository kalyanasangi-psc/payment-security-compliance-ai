import { useState } from "react";
import { Link, useOutletContext } from "react-router";
import { put, type ApiError, type Schemas } from "../api/client";
import { asApiError, usePages } from "../api/hooks";
import { may, useMembership } from "../session";
import { Failure, PagedList, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";

type Notice = Schemas["NotificationPage"]["items"][number];

/** Where the subject of a notice is shown. */
function target(n: Notice, reviews: boolean): string | undefined {
  const subject = encodeId(n.subjectId);
  switch (n.subjectKind) {
    case "review_task":
      // Whoever only reported something may be told of the decision, but has no access to reviews.
      return reviews ? `/reviews/${subject}` : undefined;
    case "webauthn_credential":
      return "/passkeys";
    case "recovery_request":
      return "/administration/key-recovery";
    case "connection":
      return `/connections/${subject}`;
    case "quota":
      return "/administration/usage";
  }
  if (!n.organizationId || !n.assessmentId) return undefined;
  const base = `/organizations/${encodeId(n.organizationId)}/assessments/${encodeId(n.assessmentId)}`;
  const PLACES = {
    evidence_request: "requests",
    evidence_upload: "evidence",
    remediation: `measures/${subject}`,
    agent_run: "ai",
    assessment: "",
    assessor_note: `requirements/${encodeId(n.requirementId ?? "")}`,
  };
  return `${base}/${PLACES[n.subjectKind]}`.replace(/\/$/, "");
}

/** What concerns this person. A notice disappears by itself when it no longer does. */
export function Notifications() {
  const pages = usePages<Notice>("/notifications");
  const counted = useOutletContext<() => void>();
  const reviews = may(useMembership(), "decideReview");
  const [error, setError] = useState<ApiError>();
  const read = async (path: string, listed: boolean) => {
    setError(undefined);
    try {
      await put(path);
      counted();
      if (listed) pages.first.reload();
    } catch (failure) {
      setError(asApiError(failure));
    }
  };
  return (
    <>
      <ScreenTitle>Notifications</ScreenTitle>
      <p>
        <Link to="/notifications/settings">Choose which emails you get</Link>
      </p>
      {error && <Failure error={error} />}
      <PagedList pages={pages} empty="There is nothing new for you.">
        {(items) => (
          <>
            {items.some((n) => !n.read) && (
              <button type="button" onClick={() => void read("/notifications/read", true)}>
                Mark all as read
              </button>
            )}
            <ul className="entries" aria-label="Notifications, newest first">
              {items.map((n) => {
                const to = target(n, reviews);
                const open = () => {
                  if (!n.read) void read(`/notifications/${encodeId(n.notificationId)}/read`, false);
                };
                return (
                  <li key={n.notificationId}>
                    <p>
                      {!n.read && <strong>New: </strong>}
                      {to === undefined ? (
                        n.text
                      ) : (
                        <Link to={to} onClick={open}>
                          {n.text}
                        </Link>
                      )}
                    </p>
                    <p className="hint">{new Date(n.createdAt).toLocaleString()}</p>
                  </li>
                );
              })}
            </ul>
          </>
        )}
      </PagedList>
    </>
  );
}
