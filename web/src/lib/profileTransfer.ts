import type { ReportProgress } from './dataProgress';

async function readBlob(stream: ReadableStream<Uint8Array>, total: number, report: ReportProgress, type: string) {
  const reader = stream.getReader();
  const parts: BlobPart[] = [];
  let received = 0;
  let shown: number | null = 0;
  report(0);
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      parts.push(value);
      received += value.byteLength;
      const percent = received <= total ? Math.floor(100 * received / total) : null;
      if (percent !== shown) {
        shown = percent;
        report(percent == null ? null : percent / 100);
      }
    }
  } finally {
    reader.releaseLock();
  }
  report(received === total ? 1 : null);
  return new Blob(parts, { type });
}

export async function readProfileFile(file: File, report: ReportProgress) {
  return file.size ? (await readBlob(file.stream(), file.size, report, file.type)).text() : file.text();
}

export function readProfileResponse(response: Response, report: ReportProgress) {
  const encoding = response.headers.get('content-encoding');
  // The fetch stream is decoded. Content-Length may count compressed bytes instead.
  const decodedSize = Number(response.headers.get('x-ticksight-profile-bytes'));
  const total = decodedSize || (!encoding || encoding === 'identity' ? Number(response.headers.get('content-length')) : 0);
  return response.body && Number.isSafeInteger(total) && total > 0
    ? readBlob(response.body, total, report, response.headers.get('content-type') ?? '')
    : response.blob();
}
