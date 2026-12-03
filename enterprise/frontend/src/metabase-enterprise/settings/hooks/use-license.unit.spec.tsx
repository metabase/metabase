import userEvent from "@testing-library/user-event";

import {
  setupTokenActivationEndpoint,
  setupTokenStatusResponse,
} from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";

import { useLicense } from "./use-license";

function LicenseActivation() {
  const { error, loading, tokenStatus, updateToken } = useLicense();
  return (
    <>
      <button onClick={() => updateToken("invalid-token")}>Activate</button>
      <div>{loading ? "Checking license" : "License check finished"}</div>
      {error && <div role="alert">{error}</div>}
      <div>{tokenStatus?.valid ? "Valid license" : "No valid license"}</div>
    </>
  );
}

describe("useLicense", () => {
  it("does not show a previously cached license after the status endpoint returns 404", async () => {
    let hasLicense = true;
    setupTokenStatusResponse(() => (hasLicense ? { valid: true } : 404));
    const { rerender } = renderWithProviders(<LicenseActivation />);
    expect(await screen.findByText("Valid license")).toBeInTheDocument();

    rerender(<div>Elsewhere</div>);
    hasLicense = false;
    rerender(<LicenseActivation />);

    expect(await screen.findByText("No valid license")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("keeps an activation error when the initial status check fails later", async () => {
    const tokenStatus = defer<Response>();
    const statusFailure = new Response(null, { status: 400 });
    setupTokenStatusResponse(tokenStatus.promise);
    setupTokenActivationEndpoint({ success: false });

    try {
      renderWithProviders(<LicenseActivation />);
      await userEvent.click(screen.getByRole("button", { name: "Activate" }));
      expect(await screen.findByRole("alert")).toHaveTextContent(
        "This token doesn't seem to be valid.",
      );
      expect(screen.getByText("Checking license")).toBeInTheDocument();

      tokenStatus.resolve(statusFailure);
      expect(
        await screen.findByText("License check finished"),
      ).toBeInTheDocument();
      expect(screen.getByRole("alert")).toHaveTextContent(
        "This token doesn't seem to be valid.",
      );
    } finally {
      tokenStatus.resolve(statusFailure);
    }
  });
});
