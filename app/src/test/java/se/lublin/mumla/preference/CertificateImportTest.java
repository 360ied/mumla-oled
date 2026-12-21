/*
 * Copyright (C) 2026 Brian Zhu
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.mumla.preference;

import junit.framework.TestCase;

import java.io.EOFException;
import java.io.IOException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.UnrecoverableKeyException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import javax.crypto.AEADBadTagException;
import javax.crypto.BadPaddingException;

public class CertificateImportTest extends TestCase {

    public void testIsPasswordFailureWithUnrecoverableKeyException() {
        Exception e = new UnrecoverableKeyException("failed to decrypt safe contents entry");
        assertTrue(CertificatesKt.isPasswordFailure(e));
    }

    public void testIsPasswordFailureWithBadPaddingException() {
        Exception e = new BadPaddingException("Given final block not properly padded");
        assertTrue(CertificatesKt.isPasswordFailure(e));
    }

    public void testIsPasswordFailureWithAEADBadTagException() {
        Exception e = new AEADBadTagException("Tag mismatch");
        assertTrue(CertificatesKt.isPasswordFailure(e));
    }

    public void testIsPasswordFailureWithWrappedBadPadding() {
        BadPaddingException bpe = new BadPaddingException("Given final block not properly padded");
        IOException ioe = new IOException("keystore password was incorrect", bpe);
        assertTrue(CertificatesKt.isPasswordFailure(ioe));
    }

    public void testIsPasswordFailureWithStandardMessages() {
        // Standard Sun/Oracle PKCS12 message
        assertTrue(CertificatesKt.isPasswordFailure(new IOException("keystore password was incorrect")));

        // Conscrypt / OpenSSL internal error
        assertTrue(CertificatesKt.isPasswordFailure(new IOException("error:1e000065:Cipher functions:OPENSSL_internal:BAD_DECRYPT")));

        // BouncyCastle message
        assertTrue(CertificatesKt.isPasswordFailure(new IOException("PKCS12 key store mac invalid - wrong password or corrupted file")));

        // Generic MAC failure
        assertTrue(CertificatesKt.isPasswordFailure(new IOException("MAC verification failed")));

        // Key recovery failure
        assertTrue(CertificatesKt.isPasswordFailure(new KeyStoreException("Get Key failed")));
    }

    public void testIsPasswordFailureNegativeCases() {
        // Truncated / empty file
        assertFalse(CertificatesKt.isPasswordFailure(new EOFException()));

        // Corrupted ASN.1 DER tag
        assertFalse(CertificatesKt.isPasswordFailure(new IOException("Tag number over 30 at 18 is not supported")));

        // Incompatible file / random stream
        assertFalse(CertificatesKt.isPasswordFailure(new IOException("toDerInputStream rejects tag type 0")));

        // Generic I/O error
        assertFalse(CertificatesKt.isPasswordFailure(new IOException("Read failed")));

        // Word boundary: "machine" should not match "\bmac\b"
        assertFalse(CertificatesKt.isPasswordFailure(new IOException("Error reading file from machine storage")));

        // Corrupted certificate payload must fail fast without prompting for password
        assertFalse(CertificatesKt.isPasswordFailure(new CertificateException("Could not parse certificate")));
        assertFalse(CertificatesKt.isPasswordFailure(new CertificateEncodingException("Invalid encoding")));

        // Unsupported cipher algorithm must fail fast without prompting for password
        assertFalse(CertificatesKt.isPasswordFailure(new NoSuchAlgorithmException("Unsupported algorithm")));
    }
}
