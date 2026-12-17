import { useDisclosure } from "@mantine/hooks";
import { type ReactNode, useId, useState } from "react";

import { ActionIcon } from "../../buttons/ActionIcon";
import { Button } from "../../buttons/Button";
import { UnstyledButton } from "../../buttons/UnstyledButton";
import { Icon } from "../../icons/Icon";
import { Checkbox } from "../../inputs/Checkbox";
import { Radio } from "../../inputs/Radio";
import { Group, Stack } from "../../layout";
import { Popover } from "../../overlays/Popover";
import { Divider } from "../../utils/Divider";

import S from "./TestRunFilters.module.css";

interface Option {
  value: string;
  label: string;
}

type TimeFilter = {
  value?: string;
  displayValue?: ReactNode;
  onChange: (value: string | undefined) => void;
} & (
  | { options: readonly Option[]; renderPicker?: never }
  | {
      options?: never;
      renderPicker: (change: (value: string | null) => void) => ReactNode;
    }
);

interface StatusFilter {
  values: readonly string[];
  options: readonly Option[];
  single?: boolean;
  displayValue?: ReactNode;
  onChange: (values: string[]) => void;
}

export interface TestRunFiltersProps {
  filters: { startedAt: TimeFilter; endedAt: TimeFilter; status: StatusFilter };
  labels: {
    startedAt: string;
    endedAt: string;
    status: string;
    addFilter: string;
    updateFilter: string;
    clearFilter: string;
  };
}

export function TestRunFilters({ filters, labels }: TestRunFiltersProps) {
  const { status } = filters;
  const selected = status.options.filter((option) =>
    status.values.includes(option.value),
  );
  return (
    <Group gap="var(--test-card-padding, var(--mantine-spacing-lg))">
      {(["startedAt", "endedAt"] as const).map((key) => {
        const filter = filters[key];
        const label = filter.options?.find(
          (option) => option.value === filter.value,
        )?.label;
        return (
          <Filter
            key={key}
            label={labels[key]}
            icon="calendar"
            value={filter.displayValue ?? label ?? filter.value}
            clearLabel={labels.clearFilter}
            onClear={() => filter.onChange(undefined)}
          >
            {(close) => {
              function choose(value: string | null) {
                close();
                filter.onChange(value ?? undefined);
              }
              if (filter.renderPicker) {
                return filter.renderPicker(choose);
              }
              return (
                <Stack p="sm" gap="xxs">
                  {filter.options.map((option) => (
                    <Button
                      key={option.value}
                      variant="subtle"
                      justify="start"
                      onClick={() => choose(option.value)}
                    >
                      {option.label}
                    </Button>
                  ))}
                </Stack>
              );
            }}
          </Filter>
        );
      })}
      <Filter
        label={labels.status}
        icon="check_filled"
        value={
          status.displayValue ??
          (selected.length
            ? selected.map((option) => option.label).join(", ")
            : null)
        }
        clearLabel={labels.clearFilter}
        onClear={() => status.onChange([])}
      >
        {(close) => (
          <StatusPicker
            status={status}
            submitLabel={
              status.values.length ? labels.updateFilter : labels.addFilter
            }
            close={close}
          />
        )}
      </Filter>
    </Group>
  );
}

interface FilterProps {
  label: string;
  icon: "calendar" | "check_filled";
  value: ReactNode;
  clearLabel: string;
  onClear: () => void;
  children: (close: () => void) => ReactNode;
}

function Filter({
  label,
  icon,
  value,
  clearLabel,
  onClear,
  children,
}: FilterProps) {
  const [opened, { close, toggle }] = useDisclosure(false);
  const legendId = useId();
  const valueId = useId();
  return (
    <div className={S.filter}>
      <Popover
        opened={opened}
        position="bottom-start"
        onDismiss={close}
        returnFocus
      >
        <Popover.Target>
          <UnstyledButton
            type="button"
            className={S.trigger}
            aria-label={value != null ? undefined : label}
            aria-labelledby={
              value != null ? `${legendId} ${valueId}` : undefined
            }
            onClick={toggle}
          >
            {value != null ? (
              <>
                <span id={legendId} className={S.legend}>
                  {label}
                </span>
                <strong id={valueId}>{value}</strong>
              </>
            ) : (
              <>
                <Icon name={icon} c="text-secondary" aria-hidden />
                {label}
                <Icon name="chevrondown" aria-hidden ms="sm" />
              </>
            )}
          </UnstyledButton>
        </Popover.Target>
        <Popover.Dropdown>{opened && children(close)}</Popover.Dropdown>
      </Popover>
      {value != null && (
        <ActionIcon
          variant="subtle"
          aria-label={`${clearLabel}: ${label}`}
          me="xxs"
          onClick={() => {
            close();
            onClear();
          }}
        >
          <Icon name="close" aria-hidden />
        </ActionIcon>
      )}
    </div>
  );
}

function StatusPicker({
  status,
  submitLabel,
  close,
}: {
  status: StatusFilter;
  submitLabel: string;
  close: () => void;
}) {
  const [values, setValues] = useState([...status.values]);
  return (
    <form
      onSubmit={(event) => {
        event.preventDefault();
        if (values.length) {
          close();
          status.onChange(values);
        }
      }}
    >
      <Stack p="lg" miw="12rem">
        {status.single ? (
          <Radio.Group
            value={values[0] ?? ""}
            onChange={(value) => setValues([value])}
          >
            <Stack>
              {status.options.map((option) => (
                <Radio key={option.value} {...option} />
              ))}
            </Stack>
          </Radio.Group>
        ) : (
          <Checkbox.Group value={values} onChange={setValues}>
            <Stack>
              {status.options.map((option) => (
                <Checkbox key={option.value} {...option} />
              ))}
            </Stack>
          </Checkbox.Group>
        )}
      </Stack>
      <Divider />
      <Group p="lg" justify="end">
        <Button type="submit" variant="filled" disabled={!values.length}>
          {submitLabel}
        </Button>
      </Group>
    </form>
  );
}
