import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { CollectionAuthorityLevelIcon } from "./CollectionAuthorityLevelIcon";

describe("CollectionAuthorityLevelIcon", () => {
  beforeEach(() => {
    mockSettings({
      "token-features": createMockTokenFeatures({ official_collections: true }),
    });
    setupEnterpriseOnlyPlugin("official_collections");
  });

  describe("regular collections", () => {
    [
      {
        name: "collection without authority level",
        collection: createMockCollection({ authority_level: undefined }),
      },
      {
        name: "regular collection",
        collection: createMockCollection({
          authority_level: null,
        }),
      },
    ].forEach(({ collection, name }) => {
      it(`doesn't render for ${name}`, () => {
        renderWithProviders(
          <CollectionAuthorityLevelIcon collection={collection} />,
        );
        expect(screen.queryByLabelText("folder icon")).not.toBeInTheDocument();
      });
    });
  });

  describe("official collections", () => {
    const OFFICIAL_COLLECTION = createMockCollection({
      authority_level: "official",
    });

    function renderOfficialCollection({
      collection = OFFICIAL_COLLECTION,
      ...props
    }: any = {}) {
      renderWithProviders(
        <CollectionAuthorityLevelIcon collection={collection} {...props} />,
      );
    }

    function queryOfficialIcon() {
      return screen.getByLabelText("official_collection icon");
    }

    it(`renders correctly`, () => {
      renderOfficialCollection();
      expect(queryOfficialIcon()).toBeInTheDocument();
    });

    it("doesn't render when synced content is official", () => {
      renderWithProviders(
        <CollectionAuthorityLevelIcon collection={OFFICIAL_COLLECTION} />,
        {
          storeInitialState: createMockState({
            settings: mockSettings({
              "git-sync-enabled": true,
              "git-sync-mark-official": true,
            }),
          }),
        },
      );
      expect(
        screen.queryByLabelText("official_collection icon"),
      ).not.toBeInTheDocument();
    });

    it("renders when remote sync is disabled and git-sync-mark-official is on", () => {
      renderWithProviders(
        <CollectionAuthorityLevelIcon collection={OFFICIAL_COLLECTION} />,
        {
          storeInitialState: createMockState({
            settings: mockSettings({
              "git-sync-enabled": false,
              "git-sync-mark-official": true,
            }),
          }),
        },
      );
      expect(queryOfficialIcon()).toBeInTheDocument();
    });

    it("renders when remote sync is enabled and synced content is not official", () => {
      renderWithProviders(
        <CollectionAuthorityLevelIcon collection={OFFICIAL_COLLECTION} />,
        {
          storeInitialState: createMockState({
            settings: mockSettings({
              "git-sync-enabled": true,
              "git-sync-mark-official": false,
            }),
          }),
        },
      );
      expect(queryOfficialIcon()).toBeInTheDocument();
    });

    it(`displays a tooltip by default`, async () => {
      renderOfficialCollection();
      await userEvent.hover(queryOfficialIcon());
      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        "Official collection",
      );
    });

    it(`can display different tooltip`, async () => {
      renderOfficialCollection({ tooltip: "belonging" });
      await userEvent.hover(queryOfficialIcon());
      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        "Belongs to an Official collection",
      );
    });

    it(`can display custom tooltip text`, async () => {
      renderOfficialCollection({ tooltip: "Hello" });
      await userEvent.hover(queryOfficialIcon());
      expect(await screen.findByRole("tooltip")).toHaveTextContent("Hello");
    });

    it(`can hide tooltip`, async () => {
      renderOfficialCollection({ tooltip: null });
      await userEvent.hover(queryOfficialIcon());
      expect(screen.queryByLabelText("tooltip")).not.toBeInTheDocument();
    });
  });
});
