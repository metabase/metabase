import S from "./ErrorBar.module.css";

type ErrorBarProps = {
  message: string;
};

export function ErrorBar({ message }: ErrorBarProps) {
  return (
    <div className={S.errorBar} role="alert">
      {message}
    </div>
  );
}
