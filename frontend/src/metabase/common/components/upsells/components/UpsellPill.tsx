import { useMount } from "react-use";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { UnstyledButton } from "metabase/ui";

import { UpsellGem } from "./UpsellGem";
import S from "./UpsellPill.module.css";
import { UpsellWrapper } from "./UpsellWrapper";
import { trackUpsellClicked, trackUpsellViewed } from "./analytics";

export function UpsellPillInner({
  children,
  url,
  campaign,
  location,
  onClick,
}: {
  children: React.ReactNode;
  url?: string;
  campaign: string;
  location: string;
  onClick?: () => void;
}) {
  useMount(() => {
    trackUpsellViewed({ location, campaign });
  });

  if (onClick) {
    return (
      <UnstyledButton
        onClick={onClick}
        onClickCapture={() => trackUpsellClicked({ location, campaign })}
        className={S.UpsellPillComponent}
        data-testid="upsell-pill"
      >
        <UpsellGem />
        {children}
      </UnstyledButton>
    );
  }

  return (
    <ExternalLink
      href={url}
      onClickCapture={() => trackUpsellClicked({ location, campaign })}
      data-testid="upsell-pill"
      className={S.UpsellPillComponent}
    >
      <UpsellGem />
      {children}
    </ExternalLink>
  );
}

export const UpsellPill = UpsellWrapper(UpsellPillInner);
