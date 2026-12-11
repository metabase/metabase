import { t } from "ttag";

import { Icon, Menu } from "metabase/ui";

import { useMiniPickerContext } from "../context";

import styles from "./MiniPickerFooter.module.css";
import { MiniPickerItem } from "./MiniPickerItem";

export function MiniPickerFooter() {
  const { canBrowse, onBrowseAll } = useMiniPickerContext();

  if (!canBrowse) {
    return null;
  }
  return (
    <>
      <Menu.Divider mx="sm" className={styles.divider} />
      <MiniPickerItem
        variant="mb-light"
        leftSection={<Icon name="search" />}
        name={t`Browse all`}
        onClick={onBrowseAll}
      />
    </>
  );
}
