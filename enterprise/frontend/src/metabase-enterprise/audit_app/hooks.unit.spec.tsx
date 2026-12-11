import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupAuditInfoEndpoint,
  setupCollectionByIdEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen } from "__support__/ui";
import type { Collection, CollectionId } from "metabase-types/api";
import {
  createMockCollection,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { useGetDefaultCollectionId } from "./hooks";

const TestComponent = ({
  collectionId,
}: {
  collectionId: CollectionId | null;
}) => {
  const defaultCollectionId = useGetDefaultCollectionId(collectionId);

  return <div>id: {JSON.stringify(defaultCollectionId)}</div>;
};

const user = createMockUser({
  id: 801,
  first_name: "Ash",
  personal_collection_id: 301,
});

const defaultCollections: Collection[] = [
  createMockCollection({ id: 101, name: "My Collection" }),
  createMockCollection({ id: 102, name: "Other Collection" }),
  createMockCollection({
    id: 202,
    name: "Instance Analytics",
    type: "instance-analytics",
    can_write: false,
  }),
  createMockCollection({ id: 203, name: "Custom Reports", can_write: true }),
  createMockCollection({
    id: 301,
    name: "Ash's Personal Collection",
    is_personal: true,
  }),
];

const setup = ({
  collectionId,
  collections,
  hasRootAccess = true,
}: {
  collectionId: CollectionId | null;
  collections: Collection[];
  hasRootAccess?: boolean;
}) => {
  const allCollections = [
    createMockCollection({
      id: "root",
      name: "Our analytics",
      can_write: hasRootAccess,
    }),
    ...collections,
  ];
  mockSettings({
    "token-features": createMockTokenFeatures({ audit_app: true }),
  });
  setupEnterpriseOnlyPlugin("audit_app");
  setupCollectionByIdEndpoint({ collections: allCollections });
  setupAuditInfoEndpoint();

  const entitiesState = createMockEntitiesState({});
  const state = createMockState({ currentUser: user, entities: entitiesState });

  renderWithProviders(<TestComponent collectionId={collectionId} />, {
    storeInitialState: state,
  });
};

describe("enterprise > useGetDefaultCollectionId", () => {
  describe("Regular Collection Source", () => {
    it("should default to the root collection", async () => {
      setup({
        collectionId: null,
        hasRootAccess: true,
        collections: defaultCollections,
      });

      expect(await screen.findByText("id: null")).toBeInTheDocument();
    });

    it("should return the user's personal collection when the user lacks write access to our analytics", async () => {
      setup({
        collectionId: null,
        hasRootAccess: false,
        collections: defaultCollections,
      });

      expect(await screen.findByText("id: 301")).toBeInTheDocument();
    });

    it("should use the passed collection id if the user has access", async () => {
      setup({
        collectionId: 101,
        hasRootAccess: false,
        collections: defaultCollections,
      });

      expect(await screen.findByText("id: 101")).toBeInTheDocument();
    });

    it("should fall back to the root collection if the user doesn't have access to the passed collection", async () => {
      setup({
        collectionId: 101,
        hasRootAccess: true,
        collections: [
          createMockCollection({
            id: 101,
            name: "My Collection",
            can_write: false,
          }),
        ],
      });

      expect(await screen.findByText("id: null")).toBeInTheDocument();
    });

    it("should fall back to the personal collection if the user doesn't have access to the passed collection or the root collection", async () => {
      setup({
        collectionId: 101,
        hasRootAccess: false,
        collections: [
          createMockCollection({
            id: 101,
            name: "My Collection",
            can_write: false,
          }),
        ],
      });

      expect(await screen.findByText("id: 301")).toBeInTheDocument();
    });
  });

  describe("Instance Analytics Source", () => {
    it("should suggest the custom reports collection if the source id is the instance analytics collection", async () => {
      setup({
        collectionId: 202,
        hasRootAccess: true,
        collections: [
          createMockCollection({
            id: 202,
            name: "Instance Analytics",
            type: "instance-analytics",
            can_write: false,
          }),
          createMockCollection({
            id: 203,
            name: "Custom Reports",
            can_write: true,
          }),
        ],
      });

      expect(await screen.findByText("id: 203")).toBeInTheDocument();
    });

    it("should not return the custom reports collection if the user lacks write access to it", async () => {
      setup({
        collectionId: 202,
        hasRootAccess: false,
        collections: [
          createMockCollection({
            id: 202,
            name: "Instance Analytics",
            type: "instance-analytics",
            can_write: false,
          }),
          createMockCollection({
            id: 203,
            name: "Custom Reports",
            can_write: false,
          }),
        ],
      });

      expect(await screen.findByText("id: 301")).toBeInTheDocument();
    });
  });
});
