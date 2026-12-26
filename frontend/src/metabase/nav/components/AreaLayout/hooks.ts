import { useHotkeys } from "@mantine/hooks";

type UseAreaLayoutShortcutsOpts = {
  isNavbarOpened: boolean;
  onNavbarToggle: (isOpened: boolean) => void;
};

export function useAreaLayoutShortcuts({
  isNavbarOpened,
  onNavbarToggle,
}: UseAreaLayoutShortcutsOpts) {
  const toggleNavbar = () => onNavbarToggle(!isNavbarOpened);
  useHotkeys([
    ["[", toggleNavbar],
    ["mod+.", toggleNavbar],
  ]);
}
