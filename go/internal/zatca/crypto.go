package zatca

import (
	"crypto/sha256"
	"crypto/x509/pkix"
	"encoding/asn1"
	"encoding/base64"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"strings"

	"github.com/decred/dcrd/dcrec/secp256k1/v4"
	"github.com/decred/dcrd/dcrec/secp256k1/v4/ecdsa"
)

// Credentials is everything derived from a device's CSID certificate and key, computed once at startup.
type Credentials struct {
	DeviceID             string
	PrivateKey           *secp256k1.PrivateKey
	PublicKey            *secp256k1.PublicKey
	CertificateBase64    string // ds:X509Certificate
	CertificateHash      string // base64(hex(sha256(CertificateBase64)))
	IssuerName           string // reversed RDNs joined by ", "
	SerialNumber         string // decimal
	PublicKeyDER         []byte // QR tag 8 (SubjectPublicKeyInfo)
	CertificateSignature []byte // QR tag 9
}

var oidSecp256k1 = asn1.ObjectIdentifier{1, 3, 132, 0, 10}

// Go's crypto/x509 refuses secp256k1 keys, so the certificate is decoded at the ASN.1 level.
type certificate struct {
	TBS       asn1.RawValue
	SigAlg    pkix.AlgorithmIdentifier
	Signature asn1.BitString
}

type tbsCertificate struct {
	Version  int `asn1:"optional,explicit,default:0,tag:0"`
	Serial   *big.Int
	SigAlg   pkix.AlgorithmIdentifier
	Issuer   asn1.RawValue
	Validity asn1.RawValue
	Subject  asn1.RawValue
	SPKI     asn1.RawValue
	Rest     []asn1.RawValue `asn1:"optional"`
}

type spki struct {
	Algorithm pkix.AlgorithmIdentifier
	PublicKey asn1.BitString
}

type ecPrivateKey struct {
	Version    int
	PrivateKey []byte
	Curve      asn1.ObjectIdentifier `asn1:"optional,explicit,tag:0"`
	PublicKey  asn1.BitString        `asn1:"optional,explicit,tag:1"`
}

type pkcs8 struct {
	Version    int
	Algorithm  pkix.AlgorithmIdentifier
	PrivateKey []byte
}

var rdnNames = map[string]string{
	"2.5.4.3": "CN", "2.5.4.6": "C", "2.5.4.10": "O", "2.5.4.11": "OU", "2.5.4.7": "L", "2.5.4.8": "ST",
	"0.9.2342.19200300.100.1.25": "DC", "1.2.840.113549.1.9.1": "E",
}

func LoadCredentials(deviceID string, certPEM, keyPEM []byte) (*Credentials, error) {
	cb, _ := pem.Decode(certPEM)
	if cb == nil || cb.Type != "CERTIFICATE" {
		return nil, errors.New("not a PEM certificate")
	}
	var cert certificate
	if _, err := asn1.Unmarshal(cb.Bytes, &cert); err != nil {
		return nil, fmt.Errorf("certificate: %w", err)
	}
	var tbs tbsCertificate
	if _, err := asn1.Unmarshal(cert.TBS.FullBytes, &tbs); err != nil {
		return nil, fmt.Errorf("tbsCertificate: %w", err)
	}
	var pub spki
	if _, err := asn1.Unmarshal(tbs.SPKI.FullBytes, &pub); err != nil {
		return nil, fmt.Errorf("subjectPublicKeyInfo: %w", err)
	}
	pubKey, err := secp256k1.ParsePubKey(pub.PublicKey.Bytes)
	if err != nil {
		return nil, fmt.Errorf("certificate public key is not secp256k1: %w", err)
	}
	var issuer pkix.RDNSequence
	if _, err := asn1.Unmarshal(tbs.Issuer.FullBytes, &issuer); err != nil {
		return nil, fmt.Errorf("issuer: %w", err)
	}
	priv, err := parsePrivateKey(keyPEM)
	if err != nil {
		return nil, err
	}
	if !priv.PubKey().IsEqual(pubKey) {
		return nil, fmt.Errorf("private key does not match the certificate of device %s", deviceID)
	}
	certB64 := base64.StdEncoding.EncodeToString(cb.Bytes)
	return &Credentials{
		DeviceID:             deviceID,
		PrivateKey:           priv,
		PublicKey:            pubKey,
		CertificateBase64:    certB64,
		CertificateHash:      Base64HexSHA256([]byte(certB64)),
		IssuerName:           issuerName(issuer),
		SerialNumber:         tbs.Serial.String(),
		PublicKeyDER:         tbs.SPKI.FullBytes,
		CertificateSignature: cert.Signature.Bytes,
	}, nil
}

func parsePrivateKey(keyPEM []byte) (*secp256k1.PrivateKey, error) {
	kb, _ := pem.Decode(keyPEM)
	if kb == nil {
		return nil, errors.New("not a PEM private key")
	}
	der := kb.Bytes
	if kb.Type == "PRIVATE KEY" {
		var p pkcs8
		if _, err := asn1.Unmarshal(der, &p); err != nil {
			return nil, fmt.Errorf("pkcs8: %w", err)
		}
		der = p.PrivateKey
	}
	var k ecPrivateKey
	if _, err := asn1.Unmarshal(der, &k); err != nil {
		return nil, fmt.Errorf("ec private key: %w", err)
	}
	if len(k.Curve) > 0 && !k.Curve.Equal(oidSecp256k1) {
		return nil, errors.New("private key curve is not secp256k1")
	}
	return secp256k1.PrivKeyFromBytes(k.PrivateKey), nil
}

func issuerName(seq pkix.RDNSequence) string {
	parts := make([]string, 0, len(seq))
	for i := len(seq) - 1; i >= 0; i-- {
		vals := make([]string, 0, len(seq[i]))
		for _, atv := range seq[i] {
			name, ok := rdnNames[atv.Type.String()]
			if !ok {
				name = atv.Type.String()
			}
			vals = append(vals, name+"="+escapeRDN(fmt.Sprint(atv.Value)))
		}
		parts = append(parts, strings.Join(vals, "+"))
	}
	return strings.Join(parts, ", ")
}

func escapeRDN(v string) string {
	var b strings.Builder
	for i, c := range v {
		if strings.ContainsRune(",+\"\\<>;", c) || (i == 0 && (c == '#' || c == ' ')) || (i == len(v)-1 && c == ' ') {
			b.WriteByte('\\')
		}
		b.WriteRune(c)
	}
	return b.String()
}

// Sign returns a DER ECDSA signature (RFC 6979 deterministic nonce, low-S) of a 32-byte digest.
func Sign(k *secp256k1.PrivateKey, digest32 []byte) []byte {
	return ecdsa.Sign(k, digest32).Serialize()
}

func SHA256(b []byte) []byte {
	h := sha256.Sum256(b)
	return h[:]
}

// Base64HexSHA256 is ZATCA's base64(hex(sha256(x))) convention for certificate/signed-properties digests.
func Base64HexSHA256(b []byte) string {
	h := sha256.Sum256(b)
	return base64.StdEncoding.EncodeToString([]byte(hex.EncodeToString(h[:])))
}
