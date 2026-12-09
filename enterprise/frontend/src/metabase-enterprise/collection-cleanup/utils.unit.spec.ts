import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { CUSTOM_INSTANCE_ANALYTICS_COLLECTION_ENTITY_ID } from "metabase/common/collections/constants";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import { createMockEntityId } from "metabase-types/api/mocks/entity-id";

import { canCleanUp } from "./utils";

describe("canCleanUp", () => {
  it("does not allow cleaning up analytics collection", () => {
    mockSettings({
      "token-features": createMockTokenFeatures({ audit_app: true }),
    });
    setupEnterpriseOnlyPlugin("audit_app");
    const collection = createMockCollection({
      entity_id: createMockEntityId(
        CUSTOM_INSTANCE_ANALYTICS_COLLECTION_ENTITY_ID,
      ),
    });
    expect(canCleanUp(collection)).toBe(false);
  });

  it("does not allow cleaning up the root trash collection", () => {
    const collection = createMockCollection({ type: "trash" });
    expect(canCleanUp(collection)).toBe(false);
  });

  it("does not allow cleaning up a collection in the trash", () => {
    const collection = createMockCollection({ archived: true });
    expect(canCleanUp(collection)).toBe(false);
  });

  it("does not allow cleaning up a sample collection", () => {
    const collection = createMockCollection({ is_sample: true });
    expect(canCleanUp(collection)).toBe(false);
  });

  it("does not allow cleaning up a collection when the user does not have write access", () => {
    const collection = createMockCollection({ can_write: false });
    expect(canCleanUp(collection)).toBe(false);
  });

  it("does allows cleaning up a collection when the user has write access", () => {
    const collection = createMockCollection({ can_write: true });
    expect(canCleanUp(collection)).toBe(true);
  });
});
