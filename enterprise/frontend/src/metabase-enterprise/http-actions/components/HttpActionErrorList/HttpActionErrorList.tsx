import { Stack, Text } from "metabase/ui";

type HttpActionErrorListProps = {
  messages: string[];
};

export function HttpActionErrorList({ messages }: HttpActionErrorListProps) {
  if (messages.length === 0) {
    return null;
  }
  return (
    <Stack gap="xs">
      {messages.map((message, index) => (
        <Text key={index} c="feedback-negative">
          {message}
        </Text>
      ))}
    </Stack>
  );
}
