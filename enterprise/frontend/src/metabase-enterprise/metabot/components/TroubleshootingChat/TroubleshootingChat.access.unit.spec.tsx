import { mockSettings } from "__support__/settings";
import { setup as setupMetabot } from "metabase/metabot/tests/utils";
import { createMockUser } from "metabase-types/api/mocks";

import { TroubleshootingChat } from "./TroubleshootingChat";
import { loadDoctorChat } from "./lazy";

// The chunk never loads, so the test reads only whether the chat asked for it.
jest.mock("./lazy", () => ({
  loadDoctorChat: jest.fn(() => new Promise(() => {})),
}));

type SetupOpts = {
  isSuperuser: boolean;
};

function setup({ isSuperuser }: SetupOpts) {
  setupMetabot({
    ui: <TroubleshootingChat />,
    currentUser: createMockUser({ is_superuser: isSuperuser }),
    storeInitialState: {
      settings: mockSettings({ "metabot-enabled?": true }),
    },
  });
}

describe("TroubleshootingChat access", () => {
  beforeEach(() => {
    jest.mocked(loadDoctorChat).mockClear();
  });

  it("loads the chat for a superuser", () => {
    setup({ isSuperuser: true });

    expect(loadDoctorChat).toHaveBeenCalledTimes(1);
  });

  it("never loads the chat for a user who is not a superuser", () => {
    setup({ isSuperuser: false });

    expect(loadDoctorChat).not.toHaveBeenCalled();
  });
});
