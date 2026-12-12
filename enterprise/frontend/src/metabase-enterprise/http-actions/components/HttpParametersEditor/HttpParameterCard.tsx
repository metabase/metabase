import { t } from "ttag";

import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { Badge, Code, Text } from "metabase/ui";
import { titleize } from "metabase/utils/formatting/strings";

import type { ParameterItem } from "../../utils";
import {
  DefinitionItem,
  DescriptionRow,
  ValueSourceBadge,
} from "../HttpActionForm";
import {
  DEFAULT_MAX_STRING_LENGTH,
  type HttpParameterLimitField,
  type HttpParameterLimits,
  type HttpParameterType,
  type HttpParameterValue,
  LIMIT_FIELDS,
  getParameterLimits,
} from "../HttpParameterInputs";

import { getParameterTypeLabel } from "./utils";

const LIMIT_ICON_NAME = "ruler";

type HttpParameterCardProps = {
  item: ParameterItem;
};

/**
 * A parameter, a region named by its label: a line of its label, the placeholder that uses it and its type, then a row
 * of each of its fields.
 */
export function HttpParameterCard({
  item: { parameter, isUsed },
}: HttpParameterCardProps) {
  return (
    <DefinitionItem
      label={parameter.name || titleize(parameter.slug)}
      details={
        <>
          <Code>{`{{params.${parameter.slug}}}`}</Code>
          <Text c="text-secondary">
            {getParameterTypeLabel(parameter.type)}
          </Text>
          {!isUsed && (
            <Badge variant="light" color="warning">
              {t`Not used`}
            </Badge>
          )}
        </>
      }
    >
      <DescriptionRow description={parameter.description} />
      <MetadataRow icon="check" muted={parameter.required !== true}>
        {parameter.required === true ? t`Required` : t`Optional`}
      </MetadataRow>
      {parameter.hidden === true && (
        <MetadataRow icon="eye_crossed_out">
          {t`Hidden`}{" "}
          <Text component="span" c="text-secondary">
            {t`The caller can't set it, so it always has its default.`}
          </Text>
        </MetadataRow>
      )}
      {parameter.type === "enum" && <ValuesRow values={parameter.values} />}
      <MetadataRow icon="bookmark" muted={parameter.default === undefined}>
        {parameter.default !== undefined
          ? getDefaultText(parameter.default)
          : t`No default`}
      </MetadataRow>
      <LimitRows type={parameter.type} limits={getParameterLimits(parameter)} />
    </DefinitionItem>
  );
}

function getDefaultText(value: HttpParameterValue): string {
  if (typeof value === "boolean") {
    return value ? t`Default: true` : t`Default: false`;
  }
  return t`Default: ${value}`;
}

/** The values an enum can have. */
function ValuesRow({ values }: { values: readonly string[] }) {
  const valueList = values.join(", ");
  return (
    <MetadataRow icon="list" muted={values.length === 0}>
      {values.length > 0 ? t`Values: ${valueList}` : t`No values`}
    </MetadataRow>
  );
}

type LimitRowsProps = {
  /** The type of the parameter. */
  type: HttpParameterType;
  limits: HttpParameterLimits;
};

/**
 * A row of each limit a parameter of `type` can have: the one it sets, else the server's cap, else none. A minimum and a
 * maximum for a number, and a maximum length for a string.
 */
function LimitRows({ type, limits }: LimitRowsProps) {
  const texts = getLimitTexts();
  return LIMIT_FIELDS[type].map((field) => {
    const { format, unset } = texts[field];
    const limit = limits[field];
    if (limit !== undefined) {
      return (
        <MetadataRow key={field} icon={LIMIT_ICON_NAME}>
          {format(limit)}
        </MetadataRow>
      );
    }
    if ("defaultLimit" in unset) {
      return (
        <MetadataRow
          key={field}
          icon={LIMIT_ICON_NAME}
          rightSection={<ValueSourceBadge source="default" />}
        >
          {format(unset.defaultLimit)}
        </MetadataRow>
      );
    }
    return (
      <MetadataRow key={field} icon={LIMIT_ICON_NAME} muted>
        {unset.message}
      </MetadataRow>
    );
  });
}

type LimitText = {
  format: (limit: number) => string;
  /** The server's cap while the limit isn't set, for a limit that has one; else what the row says. */
  unset: { defaultLimit: number } | { message: string };
};

function getLimitTexts(): Record<HttpParameterLimitField, LimitText> {
  return {
    min: {
      format: (limit) => t`Minimum: ${limit}`,
      unset: { message: t`No minimum` },
    },
    max: {
      format: (limit) => t`Maximum: ${limit}`,
      unset: { message: t`No maximum` },
    },
    max_length: {
      format: (limit) => t`Maximum length: ${limit}`,
      unset: { defaultLimit: DEFAULT_MAX_STRING_LENGTH },
    },
  };
}
