import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { App } from "./App";

describe("App", () => {
  it("renders the product name and the readiness disclaimer", () => {
    render(<App />);
    expect(screen.getByRole("heading", { level: 1 }).textContent).toContain("Compliance AI Platform");
    expect(screen.getByText(/not a certification/i)).toBeTruthy();
  });
});
