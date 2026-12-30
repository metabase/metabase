import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { FormProvider } from "metabase/forms";

import { FormCollectionAuthorityLevel } from "./FormCollectionAuthorityLevel";

type SetupOpts = {
  isRemoteSyncMarkOfficial: boolean;
};

function setup({ isRemoteSyncMarkOfficial }: SetupOpts) {
  renderWithProviders(
    <FormProvider
      initialValues={{ authority_level: null }}
      onSubmit={jest.fn<void, []>()}
    >
      <FormCollectionAuthorityLevel name="authority_level" />
    </FormProvider>,
    {
      storeInitialState: createMockState({
        settings: mockSettings({
          "git-sync-enabled": true,
          "git-sync-mark-official": isRemoteSyncMarkOfficial,
        }),
      }),
    },
  );
}

describe("FormCollectionAuthorityLevel", () => {
  it("offers collection type while synced content is not official", () => {
    setup({ isRemoteSyncMarkOfficial: false });
    expect(screen.getByText("Collection type")).toBeInTheDocument();
  });

  it("offers no collection type while synced content is official", () => {
    setup({ isRemoteSyncMarkOfficial: true });
    expect(screen.queryByText("Collection type")).not.toBeInTheDocument();
  });
});
