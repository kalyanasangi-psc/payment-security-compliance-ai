import { useState } from "react";
import type { Schemas } from "../api/client";
import { useLoad } from "../api/hooks";
import { label } from "../ui/labels";
import { Load, ScreenTitle, SelectField, TextArea } from "../ui/parts";
import { PasskeyForm } from "../ui/PasskeyForm";
import { encodeId } from "./ids";

type Recovery = Schemas["StepUpRecoveryRequest"];

/** People who lost their passkey. An administrator makes sure who is asking, outside this product. */
export function KeyRecovery() {
  const requests = useLoad<Recovery[]>("/step-up-recovery-requests");
  const [done, setDone] = useState("");
  return (
    <>
      <ScreenTitle>Lost passkeys</ScreenTitle>
      <p>
        Talk to the person before you decide, in a way that shows who they are. After you approve, their old passkeys
        stop working, they are signed out, and they can add a new one after 24 hours.
      </p>
      <p role="status">{done}</p>
      <Load of={requests}>
        {(all) => {
          const waiting = all.filter((r) => r.status === "pending");
          const decided = all.filter((r) => r.status !== "pending");
          return (
            <>
              {waiting.length === 0 && <p>Nobody is waiting for a decision.</p>}
              {waiting.map((r) => (
                <Decision
                  key={r.recoveryRequestId}
                  request={r}
                  onDone={(text) => {
                    setDone(text);
                    requests.reload();
                  }}
                />
              ))}
              {decided.length > 0 && (
                <>
                  <h2>Decided</h2>
                  <ul className="entries">
                    {decided.map((r) => (
                      <li key={r.recoveryRequestId}>
                        {r.email ?? "Somebody who left"}: {label(r.status).toLowerCase()}, asked{" "}
                        {new Date(r.requestedAt).toLocaleString()}
                      </li>
                    ))}
                  </ul>
                </>
              )}
            </>
          );
        }}
      </Load>
    </>
  );
}

const METHODS = [
  { value: "video_call", text: "In a video call" },
  { value: "in_person", text: "In person" },
  { value: "phone_callback", text: "I called them on a number I know" },
  { value: "manager_confirmation", text: "Their manager confirmed it" },
];

function Decision({ request, onDone }: { request: Recovery; onDone: (text: string) => void }) {
  const [decision, setDecision] = useState("");
  const [method, setMethod] = useState("");
  const [reference, setReference] = useState("");
  const who = request.email ?? "Somebody";
  const approve = decision === "approve";
  return (
    <PasskeyForm
      title={`${who} asks for a new passkey`}
      statement={
        decision === ""
          ? "Choose what you decide."
          : approve
            ? `I made sure that ${who} is asking, and approve a new passkey.`
            : `I refuse a new passkey for ${who}. Nothing changes for them.`
      }
      path={`/step-up-recovery-requests/${encodeId(request.recoveryRequestId)}/decision`}
      body={{ decision, outOfBandVerification: { method, reference: reference.trim() } }}
      terms={{
        approval: {
          action: "decideStepUpRecovery",
          resourceType: "recovery_request",
          resourceId: request.recoveryRequestId,
        },
      }}
      onDone={() => {
        onDone(approve ? `${who} can add a new passkey in 24 hours.` : `The request of ${who} was refused.`);
      }}
    >
      <p>Asked {new Date(request.requestedAt).toLocaleString()}</p>
      <SelectField
        label="Decision"
        value={decision}
        options={[
          { value: "approve", text: "Approve" },
          { value: "reject", text: "Refuse" },
        ]}
        onChange={setDecision}
      />
      <SelectField label="How did you check who is asking?" value={method} options={METHODS} onChange={setMethod} />
      <TextArea label="What did you check, and when?" maxLength={500} value={reference} onChange={setReference} />
    </PasskeyForm>
  );
}
