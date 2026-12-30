import { useState } from "react";
import { useNavigate } from "react-router";
import type { Schemas } from "../api/client";
import { useAll } from "../api/hooks";
import { label } from "../ui/labels";
import { Choices, DateField, Load, ScreenTitle, SelectField, TextField } from "../ui/parts";
import { PasskeyForm } from "../ui/PasskeyForm";
import { encodeId } from "./ids";

/** The roles each kind of person can have; Core decides (MembershipGrants). */
const ROLES = {
  member: [
    "org_admin",
    "compliance_manager",
    "security_manager",
    "product_owner",
    "evidence_contributor",
    "security_tester",
    "internal_assessor",
    "readonly_auditor",
  ],
  external_assessor: ["external_assessor", "readonly_auditor"],
  lab: ["lab_reviewer", "readonly_auditor"],
  partner: ["evidence_contributor", "readonly_auditor"],
};
type Kind = keyof typeof ROLES;
const KINDS = Object.keys(ROLES) as Kind[];

type Access = "all" | "products" | "assessments";
const ACCESS: { value: Access; text: string }[] = [
  { value: "all", text: "Everything in the company" },
  { value: "products", text: "Only some products" },
  { value: "assessments", text: "Only some assessments" },
];

const inDays = (days: number) => new Date(Date.now() + days * 86_400_000).toLocaleDateString("sv");

/** Invites a colleague or somebody from outside, confirmed with the passkey. */
export function Invite() {
  const navigate = useNavigate();
  const [email, setEmail] = useState("");
  const [kind, setKind] = useState<Kind | "">("");
  const [roles, setRoles] = useState<string[]>([]);
  const [until, setUntil] = useState("");
  const [access, setAccess] = useState<Access>("all");
  const [products, setProducts] = useState<string[]>([]);
  const [assessments, setAssessments] = useState<string[]>([]);
  const guest = kind !== "" && kind !== "member";
  const admin = roles.includes("org_admin");
  // Only what an outside assessor does is open to somebody with single assessments.
  const assesses = kind === "external_assessor" && roles.length === 1 && roles[0] === "external_assessor";
  // Never wider than chosen: a choice that is no longer possible has to be made again.
  const limit: Access | "" = admin ? "all" : access === "assessments" && !assesses ? "" : access;
  const chosen = limit === "products" ? products : assessments;
  const complete = roles.length > 0 && limit !== "" && (limit === "all" || chosen.length > 0);
  // Until the end of the chosen day where the administrator is.
  const validTo = until === "" ? "" : new Date(`${until}T23:59:59`).toISOString();
  return (
    <>
      <ScreenTitle>Invite somebody</ScreenTitle>
      <PasskeyForm
        title="Invitation"
        statement={
          complete
            ? `${email || "This person"} (${label(kind).toLowerCase()}) gets access as ${roles.map(label).join(", ")}, to ${limit === "all" ? "everything in this company" : `${String(chosen.length)} chosen ${chosen.length === 1 ? limit.slice(0, -1) : limit} only`}${until && `, until ${new Date(validTo).toLocaleDateString()}`}.`
            : limit === ""
              ? "Choose how far the access goes: only an external assessor without another role can be limited to assessments."
              : "Choose at least one role, and at least one product or assessment if the access is limited."
        }
        path="/memberships"
        body={{ email: email.trim(), kind, roles, validTo, ...(limit === "products" && { scope: { productIds: products } }), ...(limit === "assessments" && { scope: { assessmentIds: assessments } }) }}
        ready={complete}
        terms={{ approval: { action: "grantMembership", resourceType: "memberships", resourceId: "new" } }}
        onDone={() => {
          void navigate("/administration/invitations");
        }}
      >
        <TextField label="Email address" type="email" maxLength={254} value={email} onChange={setEmail} />
        <SelectField
          label="Who is it?"
          value={kind}
          options={KINDS.map((k) => ({ value: k, text: label(k) }))}
          onChange={(value) => {
            setKind(value as Kind | "");
            setRoles([]);
            setAccess("all");
            setUntil("");
          }}
        />
        {kind !== "" && (
          <>
            <p className="hint">
              {guest
                ? "Signs in with their own company, sees the invitation there and accepts it with a passkey. At most 90 days."
                : "Signs in with your company's sign-in and has access at once. At most one year."}
            </p>
            <Choices
              legend="Roles"
              options={ROLES[kind].map((r) => ({ value: r, text: label(r) }))}
              chosen={roles}
              onChange={setRoles}
            />
            <DateField
              label="Last day of access"
              value={until}
              min={inDays(1)}
              max={inDays(guest ? 89 : 364)}
              onChange={setUntil}
            />
          </>
        )}
        {admin ? (
          <p className="hint">Administrators always have access to everything.</p>
        ) : (
          <fieldset>
            <legend>Access to</legend>
            {ACCESS.filter((a) => a.value !== "assessments" || assesses).map((a) => (
              <label key={a.value} className="choice">
                <input
                  type="radio"
                  name="access"
                  checked={limit === a.value}
                  onChange={() => {
                    setAccess(a.value);
                  }}
                />
                {a.text}
              </label>
            ))}
          </fieldset>
        )}
        {limit === "products" && <ProductChoice chosen={products} onChange={setProducts} />}
        {limit === "assessments" && <AssessmentChoice chosen={assessments} onChange={setAssessments} />}
      </PasskeyForm>
    </>
  );
}

interface Choice {
  chosen: string[];
  onChange: (chosen: string[]) => void;
}

function ProductChoice(props: Choice) {
  const organizations = useAll<Schemas["Organization"]>("/organizations");
  return (
    <Load of={organizations}>
      {(all) => all.map((o) => <OrganizationProducts key={o.organizationId} organization={o} {...props} />)}
    </Load>
  );
}

function AssessmentChoice(props: Choice) {
  const organizations = useAll<Schemas["Organization"]>("/organizations");
  return (
    <Load of={organizations}>
      {(all) => all.map((o) => <OrganizationAssessments key={o.organizationId} organization={o} {...props} />)}
    </Load>
  );
}

function OrganizationAssessments({ organization, ...choice }: Choice & { organization: Schemas["Organization"] }) {
  const assessments = useAll<Schemas["AssessmentSummary"]>(
    `/assessments?organizationId=${encodeId(organization.organizationId)}`,
  );
  return (
    <Load of={assessments}>
      {(all) =>
        all.length === 0 ? null : (
          <Choices
            legend={`Assessments of ${organization.name}`}
            options={all.map((a) => ({
              value: a.assessmentId,
              text: `${a.name} (${a.packs.map((p) => p.packId).join(", ")})`,
            }))}
            {...choice}
          />
        )
      }
    </Load>
  );
}

function OrganizationProducts({ organization, ...choice }: Choice & { organization: Schemas["Organization"] }) {
  const products = useAll<Schemas["Product"]>(`/organizations/${encodeId(organization.organizationId)}/products`);
  return (
    <Load of={products}>
      {(all) =>
        all.length === 0 ? null : (
          <Choices
            legend={`Products of ${organization.name}`}
            options={all.map((p) => ({ value: p.productId, text: p.name }))}
            {...choice}
          />
        )
      }
    </Load>
  );
}
