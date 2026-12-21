using System.Security.Cryptography;
using System.Text;

namespace MovieStick.Server.Auth;

internal static class DeviceTokens
{
    /// <summary>A new random token (256 bit, base64url).</summary>
    public static string Create() => Base64Url(RandomNumberGenerator.GetBytes(32));

    public static string Hash(string token) =>
        Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(token)));

    private static string Base64Url(byte[] bytes) =>
        Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');
}
