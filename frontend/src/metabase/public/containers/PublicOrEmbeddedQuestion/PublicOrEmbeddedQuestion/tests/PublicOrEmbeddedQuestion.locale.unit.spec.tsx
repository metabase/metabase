import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupPublicCardQueryEndpoints,
  setupPublicQuestionEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as localization from "metabase/utils/localization";
import { registerVisualizations } from "metabase/visualizations/register";
import {
  createMockColumn,
  createMockEmbedDataset,
  createMockPublicCard,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { PublicOrEmbeddedQuestion } from "../PublicOrEmbeddedQuestion";

// The setup of the other specs here mocks the visualization, which formats the dates.
registerVisualizations();

const UUID = "00000000-0000-4000-8000-000000000000";

function setup({ locale }: { locale: string }) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ whitelabel: true }),
  });
  setupEnterpriseOnlyPlugin("whitelabel");
  setupPublicQuestionEndpoints(
    UUID,
    createMockPublicCard({ name: "Public question", display: "table" }),
  );
  setupPublicCardQueryEndpoints(
    UUID,
    createMockEmbedDataset({
      data: {
        cols: [
          createMockColumn({
            name: "DATE",
            display_name: "DATE",
            base_type: "type/Date",
            effective_type: "type/Date",
          }),
        ],
        rows: [["2025-02-11"]],
      },
    }),
  );

  renderWithProviders(
    <Route
      path="public/question/:uuid"
      element={<PublicOrEmbeddedQuestion />}
    />,
    {
      storeInitialState: createMockState({ settings, currentUser: null }),
      withRouter: true,
      initialRoute: `public/question/${UUID}#locale=${locale}`,
    },
  );
}

describe("PublicOrEmbeddedQuestion > locale hash parameter (metabase#50182)", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 800, height: 400 });
  });

  afterEach(async () => {
    jest.restoreAllMocks();
    await localization.loadLocalization("en");
  });

  it("formats dates in the language of a locale that has no catalogue", async () => {
    // there is no de_CH catalogue among the available locales, only de
    setup({ locale: "de-CH" });

    expect(await screen.findByText("Februar 11, 2025")).toBeInTheDocument();
  });

  it("formats dates in English by default", async () => {
    setup({ locale: "en" });

    expect(await screen.findByText("February 11, 2025")).toBeInTheDocument();
  });
});
