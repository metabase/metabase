import { ActionIcon, Icon, Tooltip } from "metabase/ui";

type CuratedToggleProps = {
  labelWhenOn: string;
  labelWhenOff: string;
  curated?: boolean;
  onChange: (curated: boolean) => void;
};

export const CuratedToggle = ({
  labelWhenOn,
  labelWhenOff,
  curated,
  onChange,
}: CuratedToggleProps) => {
  const buttonLabel = curated ? labelWhenOn : labelWhenOff;
  return (
    <Tooltip label={buttonLabel} position="bottom">
      <ActionIcon
        variant="subtle"
        aria-label={buttonLabel}
        aria-selected={curated}
        role="switch"
        onClick={() => onChange(!curated)}
        c={curated ? "core-brand" : "text-primary"}
      >
        <Icon name="verified" />
      </ActionIcon>
    </Tooltip>
  );
};
