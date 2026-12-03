/**
 * Base64URL encoding and decoding utilities without external dependencies.
 * Conforms to RFC 4648 Section 5 (URL and Filename Safe Alphabet, no padding).
 */

export function uint8ArrayToBase64Url(bytes: Uint8Array): string {
  let binary = ''
  for (let i = 0; i < bytes.byteLength; i++) {
    binary += String.fromCharCode(bytes[i])
  }
  return btoa(binary)
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '')
}

export function base64UrlToUint8Array(base64url: string): Uint8Array {
  if (!/^[A-Za-z0-9_-]*$/.test(base64url) || base64url.length % 4 === 1) {
    throw new TypeError('Invalid Base64URL string')
  }

  // Restore standard Base64 characters and padding after validating the URL-safe alphabet.
  let base64 = base64url.replace(/-/g, '+').replace(/_/g, '/')
  while (base64.length % 4 !== 0) {
    base64 += '='
  }
  const binary = atob(base64)
  const bytes = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i)
  }
  return bytes
}

export function hexToUint8Array(hex: string): Uint8Array {
  const cleanHex = hex.replace(/\s+/g, '')
  if (cleanHex.length % 2 !== 0) {
    throw new Error('Hex string must have an even length')
  }
  if (!/^[0-9a-fA-F]*$/.test(cleanHex)) {
    throw new Error('Hex string must contain only hexadecimal characters')
  }
  const bytes = new Uint8Array(cleanHex.length / 2)
  for (let i = 0; i < cleanHex.length; i += 2) {
    bytes[i / 2] = Number.parseInt(cleanHex.substring(i, i + 2), 16)
  }
  return bytes
}

export function uint8ArrayToHex(bytes: Uint8Array): string {
  return Array.from(bytes)
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('')
}
