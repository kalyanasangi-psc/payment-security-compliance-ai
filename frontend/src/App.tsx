import { useEffect, useState } from "react";
import { BrowserRouter, Link, Navigate, Outlet, Route, Routes } from "react-router";
import { ApiError, checkSession, onSessionChanged, onSessionEnded, showsMembership, signOut } from "./api/client";
import { useLoad } from "./api/hooks";
import { Assessment } from "./screens/Assessment";
import { AssessmentLayout } from "./screens/AssessmentLayout";
import { Assessments } from "./screens/Assessments";
import { Evidence } from "./screens/Evidence";
import { EvidenceRecord } from "./screens/EvidenceRecord";
import { NewAssessment } from "./screens/NewAssessment";
import { OrganizationLayout } from "./screens/OrganizationLayout";
import { Organizations } from "./screens/Organizations";
import { Products } from "./screens/Products";
import { NewRequest } from "./screens/NewRequest";
import { Requests } from "./screens/Requests";
import { SignIn } from "./screens/SignIn";
import { UploadEvidence } from "./screens/UploadEvidence";
import { SessionContext, type Membership, useMembership } from "./session";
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
        <Route element={<Frame onSignedOut={onSignedOut} />}>
          <Route index element={<Navigate to="/organizations" replace />} />
          <Route path="organizations" element={<Organizations />} />
          <Route path="organizations/:organizationId" element={<OrganizationLayout />}>
            <Route index element={<Assessments />} />
            <Route path="products" element={<Products />} />
            <Route path="assessments/new" element={<NewAssessment />} />
            <Route path="assessments/:assessmentId" element={<AssessmentLayout />}>
              <Route index element={<Assessment />} />
              <Route path="evidence" element={<Evidence />} />
              <Route path="evidence/new" element={<UploadEvidence />} />
              <Route path="requests" element={<Requests />} />
              <Route path="requests/new" element={<NewRequest />} />
              <Route path="evidence/:evidenceId" element={<EvidenceRecord />} />
            </Route>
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

function Frame({ onSignedOut }: { onSignedOut: () => void }) {
  const membership = useMembership();
  const [error, setError] = useState<ApiError>();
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
        <p>
          {membership.tenantName}, {membership.roles.map(label).join(", ")}
        </p>
        <button type="button" onClick={() => void leave()}>
          Sign out
        </button>
      </header>
      <main id="content" tabIndex={-1}>
        {error && <Failure error={error} />}
        <Outlet />
      </main>
    </>
  );
}
