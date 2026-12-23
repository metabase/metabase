import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { render, screen } from "__support__/ui";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { CollectionInstanceAnalyticsIcon } from "./CollectionInstanceAnalyticsIcon";

describe("CollectionInstanceAnalyticsIcon", () => {
  beforeEach(() => {
    mockSettings({
      "token-features": createMockTokenFeatures({ audit_app: true }),
    });
    setupEnterpriseOnlyPlugin("audit_app");
  });

  describe("regular collections", () => {
    [
      {
        name: "collection without any type",
        collection: createMockCollection({
          type: undefined,
        }),
      },
      {
        name: "regular collection",
        collection: createMockCollection({
          type: null,
        }),
      },
    ].forEach(({ collection, name }) => {
      it(`doesn't render for ${name}`, () => {
        render(
          <CollectionInstanceAnalyticsIcon
            collection={collection}
            entity="collection"
          />,
        );
        expect(screen.queryByLabelText("audit icon")).not.toBeInTheDocument();
      });
    });
  });

  describe("instance analytics collections", () => {
    const INSTANCE_ANALYTICS_COLLECTION = createMockCollection({
      type: "instance-analytics",
    });

    function renderInstanceAnalyticsCollection({
      collection = INSTANCE_ANALYTICS_COLLECTION,
      ...props
    }: any = {}) {
      render(
        <CollectionInstanceAnalyticsIcon collection={collection} {...props} />,
      );
    }

    function queryOfficialIcon() {
      return screen.getByLabelText("audit icon");
    }

    ["collection", "dashboard", "model", "question"].forEach((entity) => {
      it(`displays the correct tooltip for ${entity}`, async () => {
        renderInstanceAnalyticsCollection({
          entity: entity,
        });
        expect(queryOfficialIcon()).toBeInTheDocument();
        await userEvent.hover(queryOfficialIcon());
        expect(await screen.findByRole("tooltip")).toHaveTextContent(
          `This is a read-only Usage Analytics ${entity}`,
        );
      });
    });
  });
});
