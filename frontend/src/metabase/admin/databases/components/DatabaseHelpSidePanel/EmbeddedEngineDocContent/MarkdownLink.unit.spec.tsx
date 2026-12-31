import type { ReactNode } from "react";

import { createMockSettingsState, createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import { createMockVersion } from "metabase-types/api/mocks";

import { MarkdownLink } from "./MarkdownLink";

interface SetupProps {
  href: string;
  children: ReactNode;
}

const setup = ({ href, children }: SetupProps) => {
  const storeInitialState = createMockState({
    settings: createMockSettingsState({
      "show-metabase-links": true,
      version: createMockVersion({ tag: "v0.1" }),
    }),
  });
  return renderWithProviders(
    <Route
      element={<MarkdownLink href={href}>{children}</MarkdownLink>}
      path="/"
    />,
    {
      initialRoute: "/",
      withRouter: true,
      storeInitialState,
    },
  );
};

describe("MarkdownLink", () => {
  it("should render a link", () => {
    setup({ href: "https://metabase.com", children: "Metabase Link" });
    expect(
      screen.getByRole("link", { name: "Metabase Link" }),
    ).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Metabase Link" })).toHaveAttribute(
      "href",
      "https://metabase.com",
    );
  });

  it("should transform relative .md file links into external doc links", () => {
    setup({ href: "../../another-file.md", children: "Metabase Link" });
    const href = screen
      .getByRole("link", { name: "Metabase Link" })
      .getAttribute("href");
    const url = new URL(href ?? "");

    expect(`${url.origin}${url.pathname}`).toBe(
      "https://www.metabase.com/docs/v0.1/another-file",
    );
    expect(url.searchParams.get("utm_content")).toBe(
      "database_help_panel-engine_docs",
    );
  });

  it("should keep the anchor of a relative .md file link", () => {
    setup({ href: "../ssh-tunnel.md#ssh-settings", children: "SSH tunnel" });
    const href = screen
      .getByRole("link", { name: "SSH tunnel" })
      .getAttribute("href");
    const url = new URL(href ?? "");

    expect(`${url.origin}${url.pathname}${url.hash}`).toBe(
      "https://www.metabase.com/docs/v0.1/databases/ssh-tunnel#ssh-settings",
    );
  });
});
