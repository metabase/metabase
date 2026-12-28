import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  createMockTokenFeatures,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

import { canConvertModelsToTransforms } from "./selectors";

type SetupOpts = {
  isAdmin: boolean;
};

function setup({ isAdmin }: SetupOpts) {
  return createMockState({
    currentUser: createMockUser({
      is_superuser: isAdmin,
      is_data_analyst: !isAdmin,
      permissions: createMockUserPermissions({ can_create_transforms: true }),
    }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({ advanced_permissions: true }),
    }),
  });
}

describe("canConvertModelsToTransforms", () => {
  it("is true for an admin", () => {
    expect(canConvertModelsToTransforms(setup({ isAdmin: true }))).toBe(true);
  });

  it("is false for a data analyst who can create transforms", () => {
    expect(canConvertModelsToTransforms(setup({ isAdmin: false }))).toBe(false);
  });
});
