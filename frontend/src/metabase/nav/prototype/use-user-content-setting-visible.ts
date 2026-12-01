import { useLocalStorage } from "@mantine/hooks";

// PROTOTYPE: whether the git integration settings page shows its "Also allow
// user-generated content?" question. Hidden unless turned on in the
// prototype controls.
const VISIBLE_KEY = "prototype-user-content-setting-visible";

export function useUserContentSettingVisible() {
  const [isVisible, setIsVisible] = useLocalStorage({
    key: VISIBLE_KEY,
    defaultValue: false,
    getInitialValueInEffect: false,
  });

  return { isVisible, setIsVisible };
}
