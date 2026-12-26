import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import type { TokenFeatures, User } from "metabase-types/api";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import {
  canAccessDataStudio,
  canAccessModelActionsMigration,
  canConvertModelActions,
  getUserCanWriteMeasures,
  getUserCanWriteSegments,
} from "./selectors";

jest.mock("metabase/utils/iframe", () => ({
  isWithinIframe: jest.fn(() => false),
}));

const { isWithinIframe } = jest.requireMock("metabase/utils/iframe");

const setup = ({
  user,
  tokenFeatures = {},
}: {
  user: Partial<User>;
  tokenFeatures?: Partial<TokenFeatures>;
}) =>
  createMockState({
    currentUser: createMockUser(user),
    settings: mockSettings({
      "token-features": createMockTokenFeatures(tokenFeatures),
    }),
  });

describe("canAccessDataStudio", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    isWithinIframe.mockReturnValue(false);
  });

  it("returns false when in embedding iframe", () => {
    isWithinIframe.mockReturnValue(true);
    const state = setup({
      user: { is_superuser: true },
      tokenFeatures: { advanced_permissions: true },
    });

    expect(canAccessDataStudio(state)).toBe(false);
  });

  it("returns true when user is admin and the feature is present", () => {
    const state = setup({
      user: { is_superuser: true, is_data_analyst: false },
      tokenFeatures: { advanced_permissions: true },
    });

    expect(canAccessDataStudio(state)).toBe(true);
  });

  it("returns true when user is admin and the feature is absent", () => {
    const state = setup({
      user: { is_superuser: true, is_data_analyst: false },
      tokenFeatures: { advanced_permissions: false },
    });

    expect(canAccessDataStudio(state)).toBe(true);
  });

  it("returns true when user is analyst and the feature is present", () => {
    const state = setup({
      user: { is_superuser: false, is_data_analyst: true },
      tokenFeatures: { advanced_permissions: true },
    });

    expect(canAccessDataStudio(state)).toBe(true);
  });

  it("returns false when user is analyst and the feature is absent", () => {
    const state = setup({
      user: { is_superuser: false, is_data_analyst: true },
      tokenFeatures: { advanced_permissions: false },
    });

    expect(canAccessDataStudio(state)).toBe(false);
  });

  it("returns false when user is neither admin nor analyst", () => {
    const state = setup({
      user: { is_superuser: false, is_data_analyst: false },
      tokenFeatures: { advanced_permissions: true },
    });

    expect(canAccessDataStudio(state)).toBe(false);
  });
});

describe("getUserCanWriteSegments and getUserCanWriteMeasures", () => {
  it.each([
    ["segments", getUserCanWriteSegments],
    ["measures", getUserCanWriteMeasures],
  ])("allows entitled data analysts to write %s", (_name, canWrite) => {
    const state = createMockState({
      currentUser: createMockUser({
        is_superuser: false,
        is_data_analyst: true,
      }),
      settings: mockSettings({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
      }),
    });

    expect(canWrite(state, false)).toBe(true);
  });
});

describe("canAccessModelActionsMigration and canConvertModelActions", () => {
  type SetupOpts = {
    isAdmin?: boolean;
    isReadOnly?: boolean;
    isEmbedded?: boolean;
  };

  const setupMigration = ({
    isAdmin = true,
    isReadOnly = false,
    isEmbedded = false,
  }: SetupOpts = {}) => {
    isWithinIframe.mockReturnValue(isEmbedded);
    return createMockState({
      currentUser: createMockUser({
        is_superuser: isAdmin,
        is_data_analyst: !isAdmin,
      }),
      settings: mockSettings({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
        "git-sync-enabled": isReadOnly,
        "git-sync-type": isReadOnly ? "read-only" : undefined,
      }),
    });
  };

  it("lets an admin open the page and convert actions", () => {
    const state = setupMigration();
    expect(canAccessModelActionsMigration(state)).toBe(true);
    expect(canConvertModelActions(state)).toBe(true);
  });

  it("lets an admin open the page but not convert actions while synced content is read-only", () => {
    const state = setupMigration({ isReadOnly: true });
    expect(canAccessModelActionsMigration(state)).toBe(true);
    expect(canConvertModelActions(state)).toBe(false);
  });

  it("does not let an entitled analyst open the page", () => {
    const state = setupMigration({ isAdmin: false });
    expect(canAccessModelActionsMigration(state)).toBe(false);
    expect(canConvertModelActions(state)).toBe(false);
  });

  it("does not let an admin in an iframe open the page", () => {
    const state = setupMigration({ isEmbedded: true });
    expect(canAccessModelActionsMigration(state)).toBe(false);
    expect(canConvertModelActions(state)).toBe(false);
  });
});
