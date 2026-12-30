using System;
using System.IO;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using Windows.Globalization;
using Windows.Graphics.Imaging;
using Windows.Media.Ocr;

namespace TachiMeowmiLauncher
{
    // WebView2 string protocol: ocr:<id>:<language>:<base64 PNG> -> ocr:<id>:ok:<text> or :error:<message>.
    internal sealed class ReaderOcr
    {
        private const int MaxBytes = 8 * 1024 * 1024;
        private const int MaxBase64 = ((MaxBytes + 2) / 3) * 4;
        private const int MaxSide = 2048;
        private const string Invalid = "error:Select a smaller, readable area of the page.";
        private const string Unavailable = "error:Install OCR for this language in Windows Settings or choose another language.";
        private const string Timeout = "error:Text recognition timed out. Select a smaller area.";
        private static readonly byte[] PngHeader = { 137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82 };
        private int busy;

        public async Task<string> ReplyAsync(string message)
        {
            const int prefixLength = 37;
            if (message.Length < prefixLength) return null;
            string prefix = message.Substring(0, prefixLength);
            if (!Regex.IsMatch(prefix, @"\Aocr:[0-9a-f]{32}:\z")) return null;
            int end = message.IndexOf(':', prefixLength, Math.Min(36, message.Length - prefixLength));
            if (end < 0 || message.Length - end - 1 > MaxBase64) return prefix + Invalid;
            string tag = message.Substring(prefixLength, end - prefixLength);
            if (tag.Length != 0 && !Regex.IsMatch(tag, @"\A[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*\z"))
                return prefix + Unavailable;
            if (Interlocked.Exchange(ref busy, 1) != 0)
                return prefix + "error:Wait for text recognition to finish.";

            // Keep the gate until Windows releases the bitmap, even if the UI times out first.
            Task<string> work = Task.Run(async delegate
            {
                try
                {
                    byte[] png = Convert.FromBase64String(message.Substring(end + 1));
                    if (!BoundedPng(png)) return Invalid;
                    using (var cancel = new CancellationTokenSource(12000))
                        return await ReadAsync(png, tag, cancel.Token);
                }
                catch (FormatException) { return Invalid; }
                catch (OperationCanceledException) { return Timeout; }
                catch (Exception) { return "error:Windows OCR could not read this selection. Check your OCR language."; }
                finally { Interlocked.Exchange(ref busy, 0); }
            });
            if (await Task.WhenAny(work, Task.Delay(12000)) != work) return prefix + Timeout;
            return prefix + await work;
        }

        // Check both dimensions in the PNG's big-endian IHDR before handing any bytes to a decoder.
        private static bool BoundedPng(byte[] png)
        {
            if (png.Length < 33 || png.Length > MaxBytes) return false;
            for (int i = 0; i < PngHeader.Length; i++)
                if (png[i] != PngHeader[i]) return false;
            for (int i = 16; i <= 20; i += 4)
            {
                if (png[i] != 0 || png[i + 1] != 0) return false;
                int side = png[i + 2] * 256 + png[i + 3];
                if (side < 1 || side > MaxSide) return false;
            }
            return true;
        }

        private static async Task<string> ReadAsync(byte[] png, string tag, CancellationToken token)
        {
            if (tag.Length != 0 && !Language.IsWellFormed(tag)) return Unavailable;
            OcrEngine engine = tag.Length == 0
                ? OcrEngine.TryCreateFromUserProfileLanguages()
                : OcrEngine.TryCreateFromLanguage(new Language(tag));
            if (engine == null) return Unavailable;
            using (var stream = new MemoryStream(png, false).AsRandomAccessStream())
            {
                var decoder = await BitmapDecoder.CreateAsync(BitmapDecoder.PngDecoderId, stream).AsTask(token);
                uint limit = Math.Min((uint)MaxSide, OcrEngine.MaxImageDimension);
                if (decoder.PixelWidth > limit || decoder.PixelHeight > limit) return Invalid;
                using (var bitmap = await decoder.GetSoftwareBitmapAsync(
                    BitmapPixelFormat.Bgra8, BitmapAlphaMode.Premultiplied).AsTask(token))
                {
                    var result = await engine.RecognizeAsync(bitmap).AsTask(token);
                    return "ok:" + result.Text;
                }
            }
        }
    }
}
