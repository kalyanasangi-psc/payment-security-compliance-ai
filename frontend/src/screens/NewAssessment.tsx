import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad } from "../api/hooks";
import { CreateForm } from "../ui/CreateForm";
import { label } from "../ui/labels";
import { Load, ScreenTitle, SelectField } from "../ui/parts";
import { encodeId } from "./ids";

export function NewAssessment() {
  const id = encodeId(useParams().organizationId);
  const navigate = useNavigate();
  const products = useLoad<Schemas["ProductPage"]>(`/organizations/${id}/products`);
  const packs = useLoad<Schemas["PackSummary"][]>("/packs");
  const [productId, setProductId] = useState("");
  const [environmentId, setEnvironmentId] = useState("");
  const [packId, setPackId] = useState("");
  return (
    <>
      <ScreenTitle>New assessment</ScreenTitle>
      <Load of={products}>
        {({ items }) =>
          items.length === 0 ? (
            <p>
              An assessment needs a product with an environment.{" "}
              <Link to={`/organizations/${id}/products`}>Create a product first</Link>.
            </p>
          ) : (
            <Load of={packs}>
              {(available) => (
                <CreateForm<Schemas["AssessmentSummary"]>
                  title="What do you want to assess?"
                  nameLabel="Name of the assessment"
                  button="Create assessment"
                  path="/assessments"
                  body={{ environmentId, packIds: [packId] }}
                  onCreated={(a) => {
                    void navigate(`/organizations/${id}/assessments/${a.assessmentId}`);
                  }}
                >
                  <SelectField
                    label="Product"
                    value={productId}
                    onChange={(value) => {
                      setProductId(value);
                      setEnvironmentId("");
                    }}
                    options={items.map((p) => ({ value: p.productId, text: p.name }))}
                  />
                  {productId !== "" && (
                    <EnvironmentField
                      key={productId}
                      productId={productId}
                      value={environmentId}
                      onChange={setEnvironmentId}
                    />
                  )}
                  <SelectField
                    label="Compliance pack"
                    value={packId}
                    onChange={setPackId}
                    options={available
                      .filter((p) => p.versions.some((v) => v.state === "published"))
                      .map((p) => ({ value: p.packId, text: p.name }))}
                  />
                </CreateForm>
              )}
            </Load>
          )
        }
      </Load>
    </>
  );
}

function EnvironmentField(props: { productId: string; value: string; onChange: (value: string) => void }) {
  const environments = useLoad<Schemas["Environment"][]>(`/products/${props.productId}/environments`);
  return (
    <Load of={environments}>
      {(items) => (
        <>
          <SelectField
            label="Environment"
            value={props.value}
            onChange={props.onChange}
            options={items.map((e) => ({ value: e.environmentId, text: `${e.name} (${label(e.kind)})` }))}
          />
          {items.length === 0 && <p className="hint">This product has no environment yet.</p>}
        </>
      )}
    </Load>
  );
}
