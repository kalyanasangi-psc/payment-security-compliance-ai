import { ScreenTitle } from "../ui/parts";

export function SignIn({ ended }: { ended: boolean }) {
  return (
    <main>
      <ScreenTitle>Payment Security &amp; Compliance AI Platform</ScreenTitle>
      {ended && <p role="status">Your session has ended. Please sign in again.</p>}
      <p>
        <a className="button primary" href="/api/v1/auth/login">
          Sign in
        </a>
      </p>
      <p className="hint">Sign in with your company account.</p>
    </main>
  );
}
