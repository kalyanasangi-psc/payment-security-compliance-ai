import { useId, useRef, useState } from "react";
import { BOX, graph, inWords, layout, mermaid, VIEWS, type View } from "./drawing";
import type { Model } from "./model";

const INK = "#1b2733";
const LINE = "#5b6b7a";
const short = (text: string, most: number) => (text.length > most ? `${text.slice(0, most - 1)}…` : text);

/** Hands over a file the browser made itself; nothing goes to a server. */
function save(name: string, content: Blob) {
  const url = URL.createObjectURL(content);
  const link = document.createElement("a");
  link.href = url;
  link.download = name;
  link.click();
  URL.revokeObjectURL(url);
}

const svgText = (svg: SVGSVGElement) => new XMLSerializer().serializeToString(svg);

/** Most pixels per side, so that every browser can draw it. */
const MOST = 8000;

async function png(svg: SVGSVGElement): Promise<Blob> {
  const { width, height } = svg.viewBox.baseVal;
  const scale = Math.min(2, MOST / width, MOST / height);
  const image = new Image();
  image.src = `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svgText(svg))}`;
  await image.decode();
  const canvas = document.createElement("canvas");
  canvas.width = Math.round(width * scale);
  canvas.height = Math.round(height * scale);
  canvas.getContext("2d")?.drawImage(image, 0, 0, canvas.width, canvas.height);
  return new Promise((done, failed) => {
    canvas.toBlob((blob) => {
      if (blob) done(blob);
      else failed(new Error("no picture"));
    }, "image/png");
  });
}

interface Props {
  model: Model;
  /** Start of the names of exported files. */
  file: string;
  onChoose?: ((elementId: string) => void) | undefined;
}

/** The model as one of six diagrams. All colours are in the picture itself, so an export looks the same. */
export function Diagram({ model, file, onChoose }: Props) {
  const [view, setView] = useState<View>("system");
  const [failed, setFailed] = useState(false);
  const svg = useRef<SVGSVGElement>(null);
  const arrow = useId();
  const picture = layout(graph(model, view));
  const words = inWords(model, view);
  const name = `${file}-${view}`;
  return (
    <section aria-label="Diagram">
      <div role="group" aria-label="Which diagram">
        {(Object.keys(VIEWS) as View[]).map((v) => (
          <button
            key={v}
            type="button"
            aria-pressed={v === view}
            onClick={() => {
              setView(v);
            }}
          >
            {VIEWS[v]}
          </button>
        ))}
      </div>
      {picture.nodes.length === 0 ? (
        <p>Nothing is recorded for this diagram yet.</p>
      ) : (
        <>
          <div className="scroll">
            <svg
              ref={svg}
              viewBox={`0 0 ${String(picture.width)} ${String(picture.height)}`}
              width={picture.width}
              height={picture.height}
              role="img"
              aria-label={`${VIEWS[view]}: ${String(picture.nodes.length)} components. The same in words is below.`}
              fontFamily="system-ui, sans-serif"
            >
              <defs>
                <marker id={arrow} viewBox="0 0 8 8" refX="8" refY="4" markerWidth="8" markerHeight="8" orient="auto">
                  <path d="M 0 0 L 8 4 L 0 8 z" fill={LINE} />
                </marker>
              </defs>
              <rect width={picture.width} height={picture.height} fill="#ffffff" />
              {picture.frames.map((f) => (
                <g key={f.id}>
                  <rect
                    x={f.x}
                    y={f.y}
                    width={f.width}
                    height={f.height}
                    rx="8"
                    fill="#f4f7fa"
                    stroke="#8a5a00"
                    strokeDasharray="6 4"
                  />
                  <text x={f.x + 10} y={f.y + 20} fontSize="13" fontWeight="600" fill="#6b4600">
                    {short(f.name, 28)}
                    <title>{f.name}</title>
                  </text>
                </g>
              ))}
              {picture.lines.map((l) => (
                <path
                  key={`${l.from} ${l.to}`}
                  d={l.path}
                  fill="none"
                  stroke={LINE}
                  strokeWidth="1.5"
                  markerEnd={`url(#${arrow})`}
                />
              ))}
              {picture.nodes.map((n) => (
                <g
                  key={n.id}
                  cursor={onChoose && "pointer"}
                  onClick={() => {
                    onChoose?.(n.id);
                  }}
                >
                  <title>{`${n.name} (${n.kind})${n.also.length > 0 ? `, also inside ${n.also.join(", ")}` : ""}`}</title>
                  <rect x={n.x} y={n.y} width={BOX.width} height={BOX.height} rx="6" fill="#ffffff" stroke={INK} />
                  <text x={n.x + 10} y={n.y + 23} fontSize="14" fontWeight="600" fill={INK}>
                    {short(n.name, 22)}
                  </text>
                  <text x={n.x + 10} y={n.y + 43} fontSize="12" fill="#44525f">
                    {short(n.also.length > 0 ? `${n.kind}, also elsewhere` : n.kind, 28)}
                  </text>
                </g>
              ))}
              {picture.lines.map((l) => (
                <text
                  key={`${l.from} ${l.to}`}
                  x={l.x}
                  y={l.y - 4}
                  fontSize="11"
                  textAnchor="middle"
                  fill={INK}
                  stroke="#ffffff"
                  strokeWidth="3"
                  paintOrder="stroke"
                >
                  {short(l.text, 24)}
                  <title>{l.text}</title>
                </text>
              ))}
            </svg>
          </div>
          <p>
            <button
              type="button"
              onClick={() => {
                if (svg.current) save(`${name}.svg`, new Blob([svgText(svg.current)], { type: "image/svg+xml" }));
              }}
            >
              Save as SVG
            </button>{" "}
            <button
              type="button"
              onClick={() => {
                if (!svg.current) return;
                setFailed(false);
                png(svg.current).then(
                  (blob) => {
                    save(`${name}.png`, blob);
                  },
                  () => {
                    setFailed(true);
                  },
                );
              }}
            >
              Save as PNG
            </button>{" "}
            <button
              type="button"
              onClick={() => {
                save(`${name}.mmd`, new Blob([mermaid(model, view)], { type: "text/plain" }));
              }}
            >
              Save as Mermaid
            </button>
          </p>
          {failed && <p role="alert">This browser could not make the picture. Save it as SVG instead.</p>}
          <details>
            <summary>This diagram in words</summary>
            {words.length === 0 ? (
              <p>No connections are recorded.</p>
            ) : (
              <ul>
                {words.map((w) => (
                  <li key={w}>{w}</li>
                ))}
              </ul>
            )}
          </details>
        </>
      )}
    </section>
  );
}
