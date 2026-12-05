import { setupHttpRequestItemsEndpoints } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";

import { HttpRequestView } from "./HttpRequestView";

describe("HttpRequestView", () => {
  it("shows a definition's request read-only, with the env defaults it relies on", async () => {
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
        envDefaults={{ linear_api_root: "https://api.linear.app" }}
      />,
    );

    expect(screen.getByLabelText("URL")).toHaveValue(
      "{{env.linear_api_root}}/graphql",
    );
    expect(screen.getByLabelText("URL")).toBeDisabled();
    expect(screen.getByLabelText("Header value")).toHaveValue(
      "application/json",
    );
    expect(
      await screen.findByText("Default: api.linear.app"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Add header" }),
    ).not.toBeInTheDocument();
  });
});
