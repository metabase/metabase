import { useHotkeys } from "@mantine/hooks";

export function useAreaLayoutShortcuts(
  isNavbarOpened: boolean,
  onNavbarToggle: (isOpened: boolean) => void,
) {
  const toggleNavbar = () => onNavbarToggle(!isNavbarOpened);
  useHotkeys([
    ["[", toggleNavbar],
    ["mod+.", toggleNavbar],
  ]);
}
