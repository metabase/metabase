import { setupHttpRequestItemsEndpoints } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";

import { HttpRequestView } from "./HttpRequestView";

describe("HttpRequestView", () => {
  it("shows a definition's request read-only", async () => {
    setupHttpRequestItemsEndpoints("secret", []);
    setupHttpRequestItemsEndpoints("env", []);
    renderWithProviders(
      <HttpRequestView
        definition={{
          env: ["linear_api_root"],
          request: {
            method: "POST",
            url: "{{env.linear_api_root}}/graphql",
            headers: { Accept: "application/json" },
          },
        }}
      />,
    );

    expect(screen.getByLabelText("URL")).toHaveValue(
      "{{env.linear_api_root}}/graphql",
    );
    expect(screen.getByLabelText("URL")).toBeDisabled();
    expect(screen.getByLabelText("Header value")).toHaveValue(
      "application/json",
    );
    expect(await screen.findByText("Not set")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Add header" }),
    ).not.toBeInTheDocument();
  });
});
