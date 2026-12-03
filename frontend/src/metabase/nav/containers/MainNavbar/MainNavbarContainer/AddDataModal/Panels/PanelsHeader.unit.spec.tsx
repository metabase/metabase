import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import { Modal } from "metabase/ui";

import { PanelsHeader } from "./PanelsHeader";

interface SetupOpts {
  showUploadsLink: boolean;
}

function HeaderInModal({ showUploadsLink }: SetupOpts) {
  return (
    <Modal.Root opened onClose={() => undefined}>
      <PanelsHeader
        showDatabasesLink
        showUploadsLink={showUploadsLink}
        showManageImports={false}
        onAddDataModalClose={() => undefined}
      />
    </Modal.Root>
  );
}

describe("PanelsHeader", () => {
  it("preserves keyboard focus on a management link when another link appears", async () => {
    const { rerender } = renderWithProviders(
      <HeaderInModal showUploadsLink={false} />,
    );

    await userEvent.tab();
    expect(
      screen.getByRole("link", { name: "Manage databases" }),
    ).toHaveFocus();

    rerender(<HeaderInModal showUploadsLink />);

    expect(
      screen.getByRole("link", { name: "Manage uploads" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Manage databases" }),
    ).toHaveFocus();
  });
});
