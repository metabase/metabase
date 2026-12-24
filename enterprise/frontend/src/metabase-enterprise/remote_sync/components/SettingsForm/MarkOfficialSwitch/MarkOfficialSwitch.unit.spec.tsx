import { renderWithProviders, screen } from "__support__/ui";
import { FormProvider } from "metabase/forms";

import { MarkOfficialSwitch } from "./MarkOfficialSwitch";

type SetupOpts = {
  markOfficial: boolean;
};

function setup({ markOfficial }: SetupOpts) {
  renderWithProviders(
    <FormProvider
      initialValues={{ markOfficial }}
      onSubmit={jest.fn<void, []>()}
    >
      <MarkOfficialSwitch />
    </FormProvider>,
  );
}

function getMarkOfficialSwitch() {
  return screen.getByRole("switch", {
    name: /Mark synced content as official/,
  });
}

describe("MarkOfficialSwitch", () => {
  it("shows enabled switch while synced content is marked official", () => {
    setup({ markOfficial: true });
    expect(getMarkOfficialSwitch()).toBeChecked();
    expect(screen.getByText("Enabled")).toBeInTheDocument();
  });

  it("shows disabled switch while synced content is not marked official", () => {
    setup({ markOfficial: false });
    expect(getMarkOfficialSwitch()).not.toBeChecked();
    expect(screen.getByText("Disabled")).toBeInTheDocument();
  });
});
