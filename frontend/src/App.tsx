import { useEffect, useState } from "react";
import { BrowserRouter, Link, Navigate, NavLink, Outlet, Route, Routes, useLocation } from "react-router";
import { ApiError, type Schemas, checkSession, onSessionChanged, onSessionEnded, showsMembership, signOut } from "./api/client";
import { useLoad } from "./api/hooks";
import { ActivityLog } from "./screens/ActivityLog";
import { Administration, AdministrationStart } from "./screens/Administration";
import { AiHelp } from "./screens/AiHelp";
import { Architecture } from "./screens/Architecture";
import { Assessment } from "./screens/Assessment";
import { AssessmentLayout } from "./screens/AssessmentLayout";
import { Assessments } from "./screens/Assessments";
import { Companies } from "./screens/Companies";
import { Connections, OneConnection } from "./screens/Connections";
import { Evidence } from "./screens/Evidence";
import { EvidenceRecord } from "./screens/EvidenceRecord";
import { Draft, Drafts, NewDraft } from "./screens/Drafts";
import { EvidencePlan } from "./screens/EvidencePlan";
import { Fieldwork } from "./screens/Fieldwork";
import { Facts } from "./screens/Facts";
import { Gaps } from "./screens/Gaps";
import { Invitations } from "./screens/Invitations";
import { Invite } from "./screens/Invite";
import { KeyRecovery } from "./screens/KeyRecovery";
import { Measure } from "./screens/Measure";
import { NewAssessment } from "./screens/NewAssessment";
import { OrganizationLayout } from "./screens/OrganizationLayout";
import { Organizations } from "./screens/Organizations";
import { Plan } from "./screens/Plan";
import { Products } from "./screens/Products";
import { NewMeasure } from "./screens/NewMeasure";
import { NewRequest } from "./screens/NewRequest";
import { Notes } from "./screens/Notes";
import { Notifications } from "./screens/Notifications";
import { NotificationSettings } from "./screens/NotificationSettings";
import { Passkeys } from "./screens/Passkeys";
import { People } from "./screens/People";
import { Report } from "./screens/Report";
import { Reports } from "./screens/Reports";
import { Requests } from "./screens/Requests";
import { ReadEvidence } from "./screens/ReadEvidence";
import { Requirement } from "./screens/Requirement";
import { Requirements } from "./screens/Requirements";
import { Review } from "./screens/Review";
import { Reviews } from "./screens/Reviews";
import { Scope } from "./screens/Scope";
import { AssessmentSearch, CompanySearch } from "./screens/Search";
import { SecurityTests } from "./screens/SecurityTests";
import { SignIn } from "./screens/SignIn";
import { Standards } from "./screens/Standards";
import { UploadEvidence } from "./screens/UploadEvidence";
import { Usage } from "./screens/Usage";
import { may, SessionContext, type Membership, useMembership } from "./session";
import { AiNotice, AiProvider } from "./ui/ai";
import { label } from "./ui/labels";
import { Failure, Load, ScreenTitle } from "./ui/parts";

export function App() {
  const [ended, setEnded] = useState(false);
  const [changed, setChanged] = useState(false);
  useEffect(() => {
    onSessionEnded(() => {
      setEnded(true);
    });
    onSessionChanged(() => {
      setChanged(true);
    });
    const back = () => {
      // A failure is reported through the two listeners above, or by the next request.
      if (document.visibilityState === "visible") checkSession().catch(() => undefined);
    };
    document.addEventListener("visibilitychange", back);
    return () => {
      document.removeEventListener("visibilitychange", back);
    };
  }, []);
  return (
    <>
      <BrowserRouter>
        {ended ? <SignedOut /> : changed ? <Changed /> : <SignedIn onSignedOut={() => { setEnded(true); }} />}
      </BrowserRouter>
      <footer>Readiness assessment platform — not a certification.</footer>
    </>
  );
}

// Whether this page has shown a session before: only then can one have "ended".
let hadSession = false;

function SignedOut() {
  return <SignIn ended={hadSession} />;
}

/** Nothing of the earlier company stays on the screen; the link loads the page anew. */
function Changed() {
  return (
    <main>
      <ScreenTitle>You signed in differently in another tab</ScreenTitle>
      <p>This tab showed another person or company. Nothing more was sent from it.</p>
      <p>
        <a className="button primary" href="/">
          Continue with the new sign-in
        </a>
      </p>
    </main>
  );
}

function SignedIn({ onSignedOut }: { onSignedOut: () => void }) {
  const memberships = useLoad<Membership[]>("/me/memberships");
  const active = memberships.status === "ready" ? memberships.data.find((m) => m.active) : undefined;
  useEffect(() => {
    if (!active) return;
    hadSession = true;
    showsMembership(active.membershipId);
  }, [active]);
  if (!active) {
    return (
      <main>
        <Load of={memberships}>{() => <p role="alert">You have no active membership.</p>}</Load>
      </main>
    );
  }
  return (
    <SessionContext value={active}>
      <Routes>
        <Route
          element={
            <AiProvider>
              <Frame onSignedOut={onSignedOut} />
            </AiProvider>
          }
        >
          <Route index element={<Navigate to="/organizations" replace />} />
          <Route path="organizations" element={<Organizations />} />
          <Route path="organizations/:organizationId" element={<OrganizationLayout />}>
            <Route index element={<Assessments />} />
            <Route path="products" element={<Products />} />
            <Route path="products/:productId/connections" element={<Connections />} />
            <Route path="environments/:environmentId/architecture" element={<Architecture />} />
            <Route path="assessments/new" element={<NewAssessment />} />
            <Route path="assessments/:assessmentId" element={<AssessmentLayout />}>
              <Route index element={<Assessment />} />
              <Route path="facts" element={<Facts />} />
              <Route path="scope" element={<Scope />} />
              <Route path="requirements" element={<Requirements />} />
              <Route path="requirements/:requirementId" element={<Requirement />} />
              <Route path="requirements/:requirementId/evidence/:evidenceId" element={<ReadEvidence />} />
              <Route path="notes" element={<Notes />} />
              <Route path="evidence" element={<Evidence />} />
              <Route path="evidence/new" element={<UploadEvidence />} />
              <Route path="plan" element={<EvidencePlan />} />
              <Route path="fieldwork" element={<Fieldwork />} />
              <Route path="drafts" element={<Drafts />} />
              <Route path="drafts/new" element={<NewDraft />} />
              <Route path="drafts/:draftId" element={<Draft />} />
              <Route path="requests" element={<Requests />} />
              <Route path="requests/new" element={<NewRequest />} />
              <Route path="evidence/:evidenceId" element={<EvidenceRecord />} />
              <Route path="standards" element={<Standards />} />
              <Route path="search" element={<AssessmentSearch />} />
              <Route path="ai" element={<AiHelp />} />
              <Route path="tests" element={<SecurityTests />} />
              <Route path="gaps" element={<Gaps />} />
              <Route path="gaps/:findingId/measure" element={<NewMeasure />} />
              <Route path="measures/:remediationId" element={<Measure />} />
              <Route path="reports" element={<Reports />} />
              <Route path="reports/:reportId" element={<Report />} />
            </Route>
          </Route>
          <Route path="connections/:connectionId" element={<OneConnection />} />
          <Route path="reviews" element={<Reviews />} />
          <Route path="reviews/:reviewId" element={<Review />} />
          <Route path="search" element={<CompanySearch />} />
          <Route path="passkeys" element={<Passkeys />} />
          <Route path="notifications" element={<Notifications />} />
          <Route path="notifications/settings" element={<NotificationSettings />} />
          <Route path="invitations" element={<Companies />} />
          <Route path="administration" element={<Administration />}>
            <Route index element={<AdministrationStart />} />
            <Route path="people" element={<People />} />
            <Route path="people/invite" element={<Invite />} />
            <Route path="invitations" element={<Invitations />} />
            <Route path="key-recovery" element={<KeyRecovery />} />
            <Route path="usage" element={<Usage />} />
            <Route path="plan" element={<Plan />} />
            <Route path="activity" element={<ActivityLog />} />
          </Route>
          <Route path="*" element={<NotFound />} />
        </Route>
      </Routes>
    </SessionContext>
  );
}

function NotFound() {
  return (
    <>
      <ScreenTitle>Page not found</ScreenTitle>
      <p>
        <Link to="/organizations">Go to the organisations</Link>
      </p>
    </>
  );
}

/**
 * How many notices are new. Asked again at every change of screen and on coming back to the tab, but
 * not by a timer: that would keep the session of somebody alive who left.
 */
function useUnread() {
  const { pathname } = useLocation();
  const unread = useLoad<Schemas["UnreadNotifications"]>("/notifications/unread");
  const { reload } = unread;
  useEffect(() => {
    reload();
  }, [pathname, reload]);
  useEffect(() => {
    const back = () => {
      if (document.visibilityState === "visible") reload();
    };
    document.addEventListener("visibilitychange", back);
    return () => {
      document.removeEventListener("visibilitychange", back);
    };
  }, [reload]);
  const { count, more } = unread.status === "ready" ? unread.data : { count: 0, more: false };
  return { text: count === 0 ? (more ? "some" : "") : `${String(count)}${more ? "+" : ""}`, reload };
}

function Frame({ onSignedOut }: { onSignedOut: () => void }) {
  const membership = useMembership();
  const [error, setError] = useState<ApiError>();
  const unread = useUnread();
  const leave = async () => {
    try {
      await signOut();
      hadSession = false;
      onSignedOut();
    } catch (failure) {
      // Never pretend: the session still exists unless Core said so.
      const shown = failure instanceof ApiError ? failure : new ApiError(0, "UNEXPECTED", "Signing out failed.");
      if (shown.status !== 401) setError(shown);
    }
  };
  return (
    <>
      <a className="skip" href="#content">
        Skip to the content
      </a>
      <header>
        <Link to="/organizations">Compliance AI Platform</Link>
        <nav aria-label="Yours">
          {may(membership, "decideReview") && <NavLink to="/reviews">Reviews</NavLink>}
          {may(membership, "searchEvidence") && <NavLink to="/search">Search evidence</NavLink>}
          <NavLink to="/notifications" end>
            Notifications{unread.text && ` (${unread.text} new)`}
          </NavLink>
          {may(membership, "listAuditEvents") && <NavLink to="/administration">Administration</NavLink>}
          <NavLink to="/invitations">My companies</NavLink>
          <NavLink to="/passkeys">My passkeys</NavLink>
        </nav>
        <p>
          {membership.tenantName}, {membership.roles.map(label).join(", ")}
        </p>
        <button type="button" onClick={() => void leave()}>
          Sign out
        </button>
        <AiNotice />
      </header>
      <main id="content" tabIndex={-1}>
        {error && <Failure error={error} />}
        <Outlet context={unread.reload} />
      </main>
    </>
  );
}
