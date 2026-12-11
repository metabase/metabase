import cx from "classnames";
import { match } from "ts-pattern";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Link } from "metabase/common/components/Link";
import { UnstyledButton } from "metabase/ui";

import S from "./UpsellCta.module.css";

export type UpsellAction =
  | { kind: "callback"; onClick: () => void }
  | { kind: "externalLink"; url: string }
  | { kind: "internalLink"; to: string };

type UpsellCtaProps = {
  upsellAction: UpsellAction;
  buttonText: string;
  onClickCapture: () => void;
  size?: "default" | "large";
  className?: string;
  style?: React.CSSProperties;
};

export function UpsellCta({
  upsellAction,
  onClickCapture,
  buttonText,
  size = "default",
  className,
  style,
}: UpsellCtaProps) {
  const finalClassnames = cx(S.UpsellCTALink, className, {
    [S.Large]: size === "large",
  });

  return match(upsellAction)
    .with({ kind: "callback" }, ({ onClick }) => (
      <UnstyledButton
        onClick={() => {
          onClick();
          onClickCapture();
        }}
        className={finalClassnames}
        style={style}
      >
        {buttonText}
      </UnstyledButton>
    ))
    .with({ kind: "externalLink" }, ({ url }) => (
      <ExternalLink
        onClickCapture={onClickCapture}
        href={url}
        className={finalClassnames}
        style={style}
      >
        {buttonText}
      </ExternalLink>
    ))
    .with({ kind: "internalLink" }, ({ to }) => (
      <Link
        onClickCapture={onClickCapture}
        to={to}
        className={finalClassnames}
        style={style}
      >
        {buttonText}
      </Link>
    ))
    .exhaustive();
}
