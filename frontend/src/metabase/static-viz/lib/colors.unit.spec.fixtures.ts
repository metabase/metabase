const host = "image/svg+xml";

export const NESTED_IMAGE_COLOR =
  '#fff"></path><image id="img" x="20" y="20" width="64" height="64" xlink:href="data:' +
  host +
  "," +
  encodeURIComponent(
    '<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" width="64" height="64" viewBox="0 0 64 64"><image width="64" height="64" xlink:href="http://INTERNAL_HOST:PORT/img.png"/></svg>',
  ) +
  '"></image><path fill="#fff';

export const INJECTED_COLOR =
  '#000" /><image href="https://attacker.example/x.svg" onload="alert(1)"/><rect fill="#000';

export const URL_PAINT = "url(https://attacker.example/x.svg#paint)";
