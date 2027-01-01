import { useRef, useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useAll, useLoad } from "../api/hooks";
import { may, useMembership } from "../session";
import { CreateForm } from "../ui/CreateForm";
import { label } from "../ui/labels";
import { Failure, Load, ScreenTitle, SelectField } from "../ui/parts";
import { encodeId } from "./ids";

type Summary = Schemas["AssessmentSummary"];
type Product = Schemas["Product"];
type Environment = Schemas["Environment"];
const KINDS: Environment["kind"][] = ["production", "staging", "test", "development"];

export function Products() {
  const membership = useMembership();
  const path = `/organizations/${encodeId(useParams().organizationId)}/products`;
  const assessments = useAll<Summary>(`/assessments?organizationId=${encodeId(useParams().organizationId)}`);
  const products = useLoad<Schemas["ProductPage"]>(path);
  return (
    <>
      <ScreenTitle>Products and environments</ScreenTitle>
      <Load of={products}>
        {({ items }) => (
          <>
            {assessments.status === "failed" && <Failure error={assessments.error} retry={assessments.reload} />}
            {items.length === 0 && <p>There are no products yet. An assessment needs a product with an environment.</p>}
            {items.map((p) => (
              <ProductPanel
                key={p.productId}
                product={p}
                assessments={assessments.status === "ready" ? assessments.data : []}
              />
            ))}
            {may(membership, "createProduct") && (
              <CreateForm
                title="New product"
                nameLabel="Name of the product"
                button="Create product"
                path={path}
                onCreated={() => {
                  if (products.status === "ready") products.reload();
                }}
              />
            )}
          </>
        )}
      </Load>
    </>
  );
}

/** The standards an environment is assessed against; they are compared in the assessment. */
function Standards({ assessments }: { assessments: Summary[] }) {
  const { organizationId } = useParams();
  const compares = may(useMembership(), "listLinkedAssessments");
  if (assessments.length === 0) return null;
  return (
    <ul>
      {assessments.map((a) => (
        <li key={a.assessmentId}>
          <Link
            to={`/organizations/${encodeId(organizationId)}/assessments/${encodeId(a.assessmentId)}${compares ? "/standards" : ""}`}
          >
            {a.packs.map((p) => p.packId).join(", ")}: {a.name}
          </Link>
        </li>
      ))}
    </ul>
  );
}

function ProductPanel({ product, assessments }: { product: Product; assessments: Summary[] }) {
  const organizationId = encodeId(useParams().organizationId);
  const membership = useMembership();
  const path = `/products/${product.productId}/environments`;
  const environments = useLoad<Environment[]>(path);
  const [adding, setAdding] = useState(false);
  const added = useRef(false);
  const [kind, setKind] = useState<string>("");
  return (
    <section aria-label={product.name} className="panel">
      <h2>{product.name}</h2>
      <Load of={environments}>
        {(items) =>
          items.length === 0 ? (
            <p>No environments yet.</p>
          ) : (
            <ul>
              {items.map((e) => (
                <li key={e.environmentId}>
                  {e.name} <span className="hint">({label(e.kind)})</span>
                  {may(membership, "listArchitectureVersions") && (
                    <>
                      {" "}
                      <Link
                        to={`/organizations/${organizationId}/environments/${encodeId(e.environmentId)}/architecture`}
                        aria-label={`Architecture of ${e.name}`}
                      >
                        Architecture
                      </Link>
                    </>
                  )}
                  <Standards assessments={assessments.filter((a) => a.environmentId === e.environmentId)} />
                </li>
              ))}
            </ul>
          )
        }
      </Load>
      {may(membership, "listConnections") && (
        <p>
          <Link to={`${encodeId(product.productId)}/connections`} aria-label={`Connections of ${product.name}`}>
            Connections
          </Link>
        </p>
      )}
      {may(membership, "createEnvironment") && !adding && (
        <button
          type="button"
          ref={(button) => {
            // Back from the form: the keyboard continues where it opened.
            if (button && added.current) button.focus();
            added.current = false;
          }}
          aria-label={`Add an environment to ${product.name}`}
          onClick={() => {
            setAdding(true);
          }}
        >
          Add an environment
        </button>
      )}
      {adding && (
        <CreateForm
          takeFocus
          title={`New environment for ${product.name}`}
          nameLabel="Name of the environment"
          button="Create environment"
          path={path}
          body={{ kind }}
          onCreated={() => {
            added.current = true;
            setAdding(false);
            setKind("");
            environments.reload();
          }}
        >
          <SelectField
            label="Kind"
            value={kind}
            onChange={setKind}
            options={KINDS.map((k) => ({ value: k, text: label(k) }))}
          />
        </CreateForm>
      )}
    </section>
  );
}
