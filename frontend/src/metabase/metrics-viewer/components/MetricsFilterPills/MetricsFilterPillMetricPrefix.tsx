import { Badge, Flex, Text } from "metabase/ui";

interface MetricsFilterPillMetricPrefixProps {
  metricName?: string;
  metricCount?: number;
}

export function MetricsFilterPillMetricPrefix({
  metricName,
  metricCount,
}: MetricsFilterPillMetricPrefixProps) {
  if (!metricName) {
    return null;
  }

  return (
    <Flex align="center">
      <Text component="span" fw={700} c="inherit" fz="inherit" lh="1">
        {metricName}
      </Text>
      {(metricCount ?? 0) > 1 && (
        <Badge
          circle
          c="core-filter"
          bg="button-light-filter-default"
          ml="xxs"
          variant="light"
        >
          {metricCount}
        </Badge>
      )}
      <Text component="span" fw={700} c="inherit" fz="inherit" lh="1">
        {", "}
      </Text>
    </Flex>
  );
}
