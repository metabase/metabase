import fetchMock from "fetch-mock";

import { act, renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { EmbeddingTheme } from "metabase-types/api";

import { EmbeddingThemeEditorApp } from "./EmbeddingThemeEditorApp";

jest.mock("./PreviewPanel", () => ({ PreviewPanel: () => null }));

const FIRST_THEME: EmbeddingTheme = {
  id: 1,
  name: "First theme",
  settings: {},
  created_at: "2024-01-01T00:00:00Z",
  updated_at: "2024-01-01T00:00:00Z",
};
const SECOND_THEME: EmbeddingTheme = {
  ...FIRST_THEME,
  id: 2,
  name: "Second theme",
};

it("opens the requested theme when its route parameter changes", async () => {
  fetchMock.get("path:/api/embed-theme/1", FIRST_THEME);
  fetchMock.get("path:/api/embed-theme/2", SECOND_THEME);
  const { router } = renderWithProviders(
    <Route
      path="/themes/:themeId"
      element={<EmbeddingThemeEditorApp basePath="/themes" />}
    />,
    { withRouter: true, initialRoute: "/themes/1" },
  );
  if (!router) {
    throw new Error("Expected the theme editor router");
  }

  expect(await screen.findByDisplayValue(FIRST_THEME.name)).toBeVisible();
  await act(async () => router.navigate("/themes/2"));

  expect(await screen.findByDisplayValue(SECOND_THEME.name)).toBeVisible();
  expect(screen.queryByDisplayValue(FIRST_THEME.name)).not.toBeInTheDocument();
  expect(screen.getByRole("button", { name: /save/i })).toBeDisabled();
});
