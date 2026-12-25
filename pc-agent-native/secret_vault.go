package main

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"strings"
	"time"
)

const (
	vaultEnvelopeTag  = 1
	vaultFormatVer    = 1
	vaultKeyBytes     = 32
	vaultIVBytes      = 12
	crockfordAlphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
)

var (
	ErrVaultSymlinkRejected = errors.New("拒绝通过符号链接访问主密钥文件")
	ErrVaultTOCTOUDetected  = errors.New("检测到密钥目录 TOCTOU 竞争变更")
	ErrVaultDecryptFailed   = errors.New("Vault 密文校验或解密失败")
	ErrVaultKeyMissing      = errors.New("Vault 主密钥文件缺失或为空")
)

type VaultEnvelope struct {
	GaliaisVault int    `json:"$galiaisVault"`
	Version      int    `json:"v"`
	Alg          string `json:"alg"`
	VaultID      string `json:"vaultId"`
	Token        string `json:"token"`
	Thing        string `json:"thing"`
	IV           string `json:"iv"`
	Tag          string `json:"tag"`
	CT           string `json:"ct"`
}

type vaultMasterFile struct {
	Version   int    `json:"v"`
	VaultID   string `json:"vaultId"`
	KeyBase64 string `json:"keyBase64"`
	CreatedAt string `json:"createdAt"`
}

type SecretVault struct {
	keyFilePath string
	vaultIDHint string
}

func NewSecretVault(cfgDir string) *SecretVault {
	return &SecretVault{
		keyFilePath: filepath.Join(cfgDir, "vault.key"),
	}
}

func zeroBytes(b []byte) {
	for i := range b {
		b[i] = 0
	}
}

// EncodeCrockfordRecoveryKey encodes a 32-byte key into a 52-char Crockford Base32 recovery key.
func EncodeCrockfordRecoveryKey(key []byte, grouped bool) (string, error) {
	if len(key) != vaultKeyBytes {
		return "", fmt.Errorf("恢复码密钥长度必须为 %d 字节，当前为 %d", vaultKeyBytes, len(key))
	}
	var out strings.Builder
	out.Grow(64)
	var bits uint
	var val uint32
	for _, b := range key {
		val = (val << 8) | uint32(b)
		bits += 8
		for bits >= 5 {
			bits -= 5
			out.WriteByte(crockfordAlphabet[(val>>bits)&31])
		}
	}
	if bits > 0 {
		out.WriteByte(crockfordAlphabet[(val<<(5-bits))&31])
	}
	raw := out.String()
	if len(raw) != 52 {
		return "", fmt.Errorf("Crockford Base32 编码长度异常: %d", len(raw))
	}
	if !grouped {
		return raw, nil
	}
	var g strings.Builder
	g.Grow(64)
	for i := 0; i < len(raw); i += 4 {
		if i > 0 {
			g.WriteByte('-')
		}
		g.WriteString(raw[i : i+4])
	}
	return g.String(), nil
}

// DecodeCrockfordRecoveryKey decodes a 52-char Crockford Base32 recovery key (case/dash/I/L/O tolerant).
func DecodeCrockfordRecoveryKey(rawCode string) ([]byte, error) {
	cleaned := strings.NewReplacer("-", "", " ", "", "\t", "", "\r", "", "\n", "").Replace(strings.ToUpper(strings.TrimSpace(rawCode)))
	if len(cleaned) != 52 {
		return nil, fmt.Errorf("无效恢复码长度：期望 52 位 Crockford Base32，当前为 %d", len(cleaned))
	}
	out := make([]byte, vaultKeyBytes)
	var bits uint
	var val uint32
	idx := 0
	for i := 0; i < len(cleaned); i++ {
		ch := cleaned[i]
		var v int
		switch ch {
		case 'O':
			v = 0
		case 'I', 'L':
			v = 1
		default:
			pos := strings.IndexByte(crockfordAlphabet, ch)
			if pos < 0 {
				zeroBytes(out)
				return nil, fmt.Errorf("恢复码包含非法字符: %c", ch)
			}
			v = pos
		}
		val = (val << 5) | uint32(v)
		bits += 5
		if bits >= 8 {
			bits -= 8
			if idx < vaultKeyBytes {
				out[idx] = byte((val >> bits) & 0xff)
				idx++
			}
		}
	}
	if idx != vaultKeyBytes {
		zeroBytes(out)
		return nil, errors.New("恢复码解码字节不足")
	}
	if bits > 0 && (val&((1<<bits)-1)) != 0 {
		zeroBytes(out)
		return nil, errors.New("恢复码尾部校验位无效")
	}
	return out, nil
}

func buildVaultAAD(tokenType, thingID, vaultID string) []byte {
	b, _ := json.Marshal([]string{"v1", tokenType, thingID, vaultID})
	return b
}

// loadMasterReadOnly never creates a new keyfile, preventing split-brain secret destruction.
func (v *SecretVault) loadMasterReadOnly() (string, []byte, error) {
	vaultID, key, found, err := readVaultKeyFileSafe(v.keyFilePath)
	if err != nil {
		return "", nil, err
	}
	if !found {
		return "", nil, ErrVaultKeyMissing
	}
	return vaultID, key, nil
}

func (v *SecretVault) loadOrCreateMaster() (string, []byte, error) {
	vaultID, key, found, err := readVaultKeyFileSafe(v.keyFilePath)
	if err != nil {
		return "", nil, err
	}
	if found {
		return vaultID, key, nil
	}
	vid := v.vaultIDHint
	if vid == "" {
		vid = "pcvault-" + randomHex(6)
	}
	newKey := make([]byte, vaultKeyBytes)
	if _, err := rand.Read(newKey); err != nil {
		return "", nil, err
	}
	payload := vaultMasterFile{
		Version:   vaultFormatVer,
		VaultID:   vid,
		KeyBase64: base64.StdEncoding.EncodeToString(newKey),
		CreatedAt: time.Now().UTC().Format(time.RFC3339),
	}
	raw, err := json.MarshalIndent(payload, "", "  ")
	if err != nil {
		zeroBytes(newKey)
		return "", nil, err
	}
	raw = append(raw, '\n')
	defer zeroBytes(raw)
	// Create exclusively without clobbering if another process raced us to create vault.key.
	created, err := writeVaultKeyFileSafe(v.keyFilePath, raw, false)
	if err != nil {
		zeroBytes(newKey)
		return "", nil, err
	}
	if !created {
		zeroBytes(newKey)
		return v.loadMasterReadOnly()
	}
	return vid, newKey, nil
}

func (v *SecretVault) ExportRecoveryKey(grouped bool) (string, string, error) {
	vid, key, err := v.loadOrCreateMaster()
	if err != nil {
		return "", "", err
	}
	defer zeroBytes(key)
	code, err := EncodeCrockfordRecoveryKey(key, grouped)
	if err != nil {
		return "", "", err
	}
	return vid, code, nil
}

// RestoreFromRecoveryKey writes the recovered 256-bit key; if vaultID is empty and an envelope
// is later opened, OpenString can fall back to the envelope's vaultID only when recovered with wildcard.
func (v *SecretVault) RestoreFromRecoveryKey(code string, vaultID string) (string, error) {
	key, err := DecodeCrockfordRecoveryKey(code)
	if err != nil {
		return "", err
	}
	defer zeroBytes(key)
	if strings.TrimSpace(vaultID) == "" {
		vaultID = "recovered"
	}
	payload := vaultMasterFile{
		Version:   vaultFormatVer,
		VaultID:   vaultID,
		KeyBase64: base64.StdEncoding.EncodeToString(key),
		CreatedAt: time.Now().UTC().Format(time.RFC3339),
	}
	raw, err := json.MarshalIndent(payload, "", "  ")
	if err != nil {
		return "", err
	}
	raw = append(raw, '\n')
	defer zeroBytes(raw)
	if _, err := writeVaultKeyFileSafe(v.keyFilePath, raw, true); err != nil {
		return "", err
	}
	return vaultID, nil
}

func (v *SecretVault) RotateMasterKey() (string, string, error) {
	newKey := make([]byte, vaultKeyBytes)
	if _, err := rand.Read(newKey); err != nil {
		return "", "", err
	}
	defer zeroBytes(newKey)
	vid := "pcvault-" + randomHex(6)
	payload := vaultMasterFile{
		Version:   vaultFormatVer,
		VaultID:   vid,
		KeyBase64: base64.StdEncoding.EncodeToString(newKey),
		CreatedAt: time.Now().UTC().Format(time.RFC3339),
	}
	raw, err := json.MarshalIndent(payload, "", "  ")
	if err != nil {
		return "", "", err
	}
	raw = append(raw, '\n')
	defer zeroBytes(raw)
	if _, err := writeVaultKeyFileSafe(v.keyFilePath, raw, true); err != nil {
		return "", "", err
	}
	code, err := EncodeCrockfordRecoveryKey(newKey, true)
	if err != nil {
		return "", "", err
	}
	return vid, code, nil
}

func (v *SecretVault) SealString(plaintext, tokenType, thingID string) (*VaultEnvelope, error) {
	vid, key, err := v.loadOrCreateMaster()
	if err != nil {
		return nil, err
	}
	defer zeroBytes(key)
	plainBuf := []byte(plaintext)
	defer zeroBytes(plainBuf)

	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	iv := make([]byte, vaultIVBytes)
	if _, err := rand.Read(iv); err != nil {
		return nil, err
	}
	aad := buildVaultAAD(tokenType, thingID, vid)
	sealed := gcm.Seal(nil, iv, plainBuf, aad)
	tagSize := gcm.Overhead()
	ct := sealed[:len(sealed)-tagSize]
	tag := sealed[len(sealed)-tagSize:]
	return &VaultEnvelope{
		GaliaisVault: vaultEnvelopeTag,
		Version:      vaultFormatVer,
		Alg:          "aes-256-gcm",
		VaultID:      vid,
		Token:        tokenType,
		Thing:        thingID,
		IV:           base64.StdEncoding.EncodeToString(iv),
		Tag:          base64.StdEncoding.EncodeToString(tag),
		CT:           base64.StdEncoding.EncodeToString(ct),
	}, nil
}

func (v *SecretVault) OpenString(env *VaultEnvelope, tokenType, thingID string) (string, error) {
	if env == nil || env.GaliaisVault != vaultEnvelopeTag || env.Alg != "aes-256-gcm" {
		return "", ErrVaultDecryptFailed
	}
	// Never create a brand new random key on read!
	vid, key, err := v.loadMasterReadOnly()
	if err != nil {
		return "", err
	}
	defer zeroBytes(key)
	aadVaultID := vid
	if vid == "recovered" && env.VaultID != "" {
		// Recovery key restored without explicit vaultId: verify envelope's claimed vaultId cryptographically via GCM AAD.
		aadVaultID = env.VaultID
	} else if env.VaultID != "" && env.VaultID != vid {
		return "", fmt.Errorf("%w: vaultId mismatch", ErrVaultDecryptFailed)
	}
	iv, err := base64.StdEncoding.DecodeString(env.IV)
	if err != nil || len(iv) != vaultIVBytes {
		return "", ErrVaultDecryptFailed
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return "", err
	}
	tag, err := base64.StdEncoding.DecodeString(env.Tag)
	if err != nil || len(tag) != gcm.Overhead() {
		return "", ErrVaultDecryptFailed
	}
	ct, err := base64.StdEncoding.DecodeString(env.CT)
	if err != nil {
		return "", ErrVaultDecryptFailed
	}
	aad := buildVaultAAD(tokenType, thingID, aadVaultID)
	combined := make([]byte, 0, len(ct)+len(tag))
	combined = append(combined, ct...)
	combined = append(combined, tag...)
	plain, err := gcm.Open(nil, iv, combined, aad)
	if err != nil {
		return "", fmt.Errorf("%w: %v", ErrVaultDecryptFailed, err)
	}
	defer zeroBytes(plain)
	return string(plain), nil
}

func parseMasterFileBytes(raw []byte) (string, []byte, error) {
	var mf vaultMasterFile
	if err := json.Unmarshal(raw, &mf); err != nil {
		return "", nil, err
	}
	key, err := base64.StdEncoding.DecodeString(strings.TrimSpace(mf.KeyBase64))
	if err != nil || len(key) != vaultKeyBytes {
		zeroBytes(key)
		return "", nil, errors.New("主密钥文件损坏：密钥长度无效")
	}
	vid := strings.TrimSpace(mf.VaultID)
	if vid == "" {
		vid = "default"
	}
	return vid, key, nil
}
