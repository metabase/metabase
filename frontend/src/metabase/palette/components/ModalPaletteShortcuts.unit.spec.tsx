import userEvent from "@testing-library/user-event";
import { KBarProvider } from "kbar";

import { render } from "__support__/ui";
import { Modal } from "metabase/ui";

import { PaletteShortcutProvider } from "./PaletteShortcutProvider";

interface TestModalsProps {
  parentOpen: boolean;
  childOpen: boolean;
  onOpen: () => void;
}

function TestModals({ parentOpen, childOpen, onOpen }: TestModalsProps) {
  return (
    <KBarProvider
      options={{ toggleShortcut: "Control+k", callbacks: { onOpen } }}
    >
      <PaletteShortcutProvider>
        <Modal opened={parentOpen} onClose={() => {}}>
          Parent
        </Modal>
        <Modal.Root opened={childOpen} onClose={() => {}}>
          <Modal.Content>Child</Modal.Content>
        </Modal.Root>
      </PaletteShortcutProvider>
    </KBarProvider>
  );
}

it("blocks the palette until the last open modal closes", async () => {
  const onOpen = jest.fn<void, []>();
  const { rerender } = render(
    <TestModals parentOpen childOpen={false} onOpen={onOpen} />,
  );
  await userEvent.keyboard("{Control>}k{/Control}");
  expect(onOpen).not.toHaveBeenCalled();

  rerender(<TestModals parentOpen childOpen onOpen={onOpen} />);
  await userEvent.keyboard("{Control>}k{/Control}");
  expect(onOpen).not.toHaveBeenCalled();

  rerender(<TestModals parentOpen={false} childOpen onOpen={onOpen} />);
  await userEvent.keyboard("{Control>}k{/Control}");
  expect(onOpen).not.toHaveBeenCalled();

  rerender(<TestModals parentOpen={false} childOpen={false} onOpen={onOpen} />);
  await userEvent.keyboard("{Control>}k{/Control}");
  expect(onOpen).toHaveBeenCalledTimes(1);
});
