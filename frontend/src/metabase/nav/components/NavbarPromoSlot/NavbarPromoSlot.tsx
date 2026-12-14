import { PLUGIN_SECURITY_CENTER } from "metabase/plugins";

import { WhatsNewNotification } from "../WhatsNewNotification";

import S from "./NavbarPromoSlot.module.css";
import { WhatsNewNotification } from "./WhatsNewNotification";

export function NavbarPromoSlot() {
  const { SecurityCenterPromoCard } = PLUGIN_SECURITY_CENTER;

  return (
    <div className={S.PromoSlot}>
      <SecurityCenterPromoCard />
      <WhatsNewNotification />
    </div>
  );
}
