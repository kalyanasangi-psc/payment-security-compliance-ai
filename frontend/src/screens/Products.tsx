import { useRef, useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad } from "../api/hooks";
import { may, useMembership } from "../session";
import { CreateForm } from "../ui/CreateForm";
import { label } from "../ui/labels";
import { Load, ScreenTitle, SelectField } from "../ui/parts";
import { encodeId } from "./ids";

type Product = Schemas["Product"];
type Environment = Schemas["Environment"];
const KINDS: Environment["kind"][] = ["production", "staging", "test", "development"];

export function Products() {
  const membership = useMembership();
  const path = `/organizations/${encodeId(useParams().organizationId)}/products`;
  const products = useLoad<Schemas["ProductPage"]>(path);
  return (
    <>
      <ScreenTitle>Products and environments</ScreenTitle>
      <Load of={products}>
        {({ items }) => (
          <>
            {items.length === 0 && <p>There are no products yet. An assessment needs a product with an environment.</p>}
            {items.map((p) => (
              <ProductPanel key={p.productId} product={p} />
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

function ProductPanel({ product }: { product: Product }) {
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
