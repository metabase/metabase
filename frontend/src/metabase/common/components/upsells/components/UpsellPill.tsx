import { useMount } from "react-use";
import { match } from "ts-pattern";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Link } from "metabase/common/components/Link";
import { UnstyledButton } from "metabase/ui";

import type { UpsellAction } from "./UpsellCta";
import { UpsellGem } from "./UpsellGem";
import S from "./UpsellPill.module.css";
import { UpsellWrapper } from "./UpsellWrapper";
import { trackUpsellClicked, trackUpsellViewed } from "./analytics";

export function UpsellPillInner({
  children,
  upsellAction,
  campaign,
  location,
}: {
  children: React.ReactNode;
  upsellAction: UpsellAction;
  campaign: string;
  location: string;
}) {
  useMount(() => {
    trackUpsellViewed({ location, campaign });
  });

  const commonProps = {
    onClickCapture: () => trackUpsellClicked({ location, campaign }),
    className: S.UpsellPillComponent,
    "data-testid": "upsell-pill",
  };
  const content = (
    <>
      <UpsellGem />
      {children}
    </>
  );

  return match(upsellAction)
    .with({ kind: "callback" }, ({ onClick }) => (
      <UnstyledButton {...commonProps} onClick={onClick}>
        {content}
      </UnstyledButton>
    ))
    .with({ kind: "externalLink" }, ({ url }) => (
      <ExternalLink {...commonProps} href={url}>
        {content}
      </ExternalLink>
    ))
    .with({ kind: "internalLink" }, ({ to }) => (
      <Link {...commonProps} to={to}>
        {content}
      </Link>
    ))
    .exhaustive();
}

export const UpsellPill = UpsellWrapper(UpsellPillInner);
