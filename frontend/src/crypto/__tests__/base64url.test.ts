import { describe, expect, it } from 'vitest'
import {
  base64UrlToUint8Array,
  hexToUint8Array,
  uint8ArrayToBase64Url,
  uint8ArrayToHex,
} from '../base64url'

describe('Base64URL and hex decoding', () => {
  it('round trips arbitrary bytes through unpadded Base64URL', () => {
    const bytes = new Uint8Array([0, 1, 127, 128, 254, 255])
    const encoded = uint8ArrayToBase64Url(bytes)

    expect(encoded).not.toMatch(/[+/=]/)
    expect(base64UrlToUint8Array(encoded)).toEqual(bytes)
  })

  it.each(['a', 'abcde', 'ab+c', 'ab/c', 'ab=c', 'a b'])(
    'rejects malformed Base64URL input: %s',
    (encoded) => {
      expect(() => base64UrlToUint8Array(encoded)).toThrow(TypeError)
    }
  )

  it('decodes valid hexadecimal input', () => {
    expect(hexToUint8Array('00 aF FF')).toEqual(new Uint8Array([0, 175, 255]))
    expect(uint8ArrayToHex(new Uint8Array([0, 175, 255]))).toBe('00afff')
  })

  it('rejects invalid hexadecimal characters instead of silently converting them to zero', () => {
    expect(() => hexToUint8Array('0g')).toThrow(/hexadecimal/)
    expect(() => hexToUint8Array('gg')).toThrow(/hexadecimal/)
    expect(() => hexToUint8Array('abc')).toThrow(/even length/)
  })
})
