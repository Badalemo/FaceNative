use std::fs;
use std::sync::Arc;

use anyhow::{anyhow, Context, Result};
use log::{info, warn};
use rustpush::{
    authenticate_apple, default_provider,
    facetime::{FACETIME_SERVICE, VIDEO_SERVICE},
    login_apple_delegates, register, APSConnection, APSConnectionResource, APSState, AppleAccount, ArcAnisetteClient,
    DefaultAnisetteProvider, IDSNGMIdentity, IDSUser, KeyPairNew, LoginDelegate, LoginState, OSConfig,
    RelayConfig, VerifyBody,
};
use keystore::{keystore, KeystoreAccessRules, KeystoreDigest, KeystorePadding, RsaKey};
use serde::{Deserialize, Serialize};
use tokio::sync::Mutex;
use uuid::Uuid;

use crate::state::{load_json, load_plist, save_json, save_plist, AuthState, StatePaths, TrustedPhone};

/// Base filenames (under the engine data dir) of an externally supplied APNs
/// push identity: an X509 certificate in DER and its RSA private key in PKCS#1
/// DER. When both are present and no APS state exists yet, the identity is
/// imported into the keystore and written to `aps.plist`, so `do_connect`
/// reuses it instead of running Albert activation.
const PUSH_IDENTITY_CERT: &str = "push_cert.der";
const PUSH_IDENTITY_KEY: &str = "push_priv_pkcs1.der";
const PUSH_IDENTITY_ALIAS: &str = "activation:provisioned-pushid";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StoredAccountData {
    pub email: String,
    pub relay_host: String,
    pub persisted_json: Option<String>,
    pub registered_handles: Vec<String>,
}

pub struct AuthManager {
    paths: StatePaths,
    pub relay_config: Mutex<Option<Arc<RelayConfig>>>,
    pub aps_conn: Mutex<Option<APSConnection>>,
    pub ngm_identity: Mutex<Option<IDSNGMIdentity>>,
    pub ids_users: Arc<Mutex<Vec<IDSUser>>>,
    pending_account: Mutex<Option<AppleAccount<DefaultAnisetteProvider>>>,
    pending_anisette: Mutex<Option<ArcAnisetteClient<DefaultAnisetteProvider>>>,
    pending_sms_verify: Mutex<Option<VerifyBody>>,
    pending_email: Mutex<Option<String>>,
    pub auth_state: Mutex<AuthState>,
}

impl AuthManager {
    pub fn new(paths: StatePaths) -> Self {
        let initial_state = match (
            load_plist::<RelayConfig>(&paths.relay_config()),
            load_plist::<Vec<IDSUser>>(&paths.ids_users()),
        ) {
            (Some(relay), Some(users)) if !users.is_empty() => {
                let handles: Vec<String> = users
                    .iter()
                    .flat_map(|u| u.registration.values())
                    .flat_map(|r| r.handles.clone())
                    .collect();
                if handles.is_empty() {
                    AuthState::RelayConfigured {
                        host: relay.host.clone(),
                    }
                } else {
                    AuthState::Registered {
                        handles,
                        relay_host: relay.host.clone(),
                    }
                }
            }
            (Some(relay), _) => AuthState::RelayConfigured {
                host: relay.host.clone(),
            },
            _ => AuthState::Unconfigured,
        };

        let relay_config = load_plist::<RelayConfig>(&paths.relay_config()).map(Arc::new);
        let ids_users = load_plist::<Vec<IDSUser>>(&paths.ids_users()).unwrap_or_default();
        let ngm_identity = fs::read(paths.ngm_identity())
            .ok()
            .and_then(|bytes| IDSNGMIdentity::restore(&bytes, "facenative-ngm").ok());

        Self {
            paths,
            relay_config: Mutex::new(relay_config),
            aps_conn: Mutex::new(None),
            ngm_identity: Mutex::new(ngm_identity),
            ids_users: Arc::new(Mutex::new(ids_users)),
            pending_account: Mutex::new(None),
            pending_anisette: Mutex::new(None),
            pending_sms_verify: Mutex::new(None),
            pending_email: Mutex::new(None),
            auth_state: Mutex::new(initial_state),
        }
    }

    pub async fn configure_relay(
        &self,
        host: String,
        code: String,
        beeper_token: Option<String>,
    ) -> Result<AuthState> {
        let clean_host = host.trim().trim_end_matches('/').to_string();
        if clean_host.is_empty() || code.trim().is_empty() {
            return Err(anyhow!("Relay host URL and registration code are required"));
        }

        let token = beeper_token
            .map(|t| t.trim().to_string())
            .filter(|t| !t.is_empty());

        if !clean_host.starts_with("https://") {
            return Err(anyhow!("Use the HTTPS address of the relay bridge"));
        }
        let version = tokio::time::timeout(
            std::time::Duration::from_secs(15),
            RelayConfig::get_versions(&clean_host, code.trim(), &token),
        ).await.context("Relay timed out. Check the iPhone and bridge.")?
            .context("Relay check failed. Verify the bridge, code and iPhone connection.")?;

        let config = RelayConfig {
            version,
            icloud_ua: "com.apple.iCloudHelper/282 CFNetwork/1494.0.7 Darwin/23.4.0".to_string(),
            aoskit_version: "com.apple.AOSKit/282".to_string(),
            dev_uuid: Uuid::new_v4().to_string().to_uppercase(),
            protocol_version: 1640,
            host: clean_host.clone(),
            code: code.trim().to_string(),
            beeper_token: token,
            udid: Some(Uuid::new_v4().to_string().to_uppercase()),
        };

        save_plist(&self.paths.relay_config(), &config)?;
        *self.relay_config.lock().await = Some(Arc::new(config));

        let state = AuthState::RelayConfigured { host: clean_host };
        *self.auth_state.lock().await = state.clone();
        Ok(state)
    }

    pub async fn check_relay(&self) -> bool {
        let Some(config) = self.relay_config.lock().await.clone() else { return false };
        config.host.starts_with("https://") && matches!(tokio::time::timeout(
            std::time::Duration::from_secs(15),
            RelayConfig::get_versions(&config.host, &config.code, &config.beeper_token),
        ).await, Ok(Ok(_)))
    }

    /// If an externally supplied device push identity has been dropped into the
    /// data dir, import it and seed `aps.plist` so Albert activation is skipped.
    /// No-op when the files are absent or an APS state already exists. Runs
    /// once: the input files are renamed on success.
    fn maybe_provision_push_identity(&self) -> Result<()> {
        let cert_path = self.paths.root.join(PUSH_IDENTITY_CERT);
        let key_path = self.paths.root.join(PUSH_IDENTITY_KEY);
        if !cert_path.exists() || !key_path.exists() {
            return Ok(());
        }
        if self.paths.aps_state().exists() {
            info!("push identity files present but aps.plist already exists; leaving live state untouched");
            return Ok(());
        }

        info!("provisioning APNs push identity from supplied device certificate");
        let cert_der = fs::read(&cert_path).context("reading push identity certificate")?;
        let key_der = fs::read(&key_path).context("reading push identity private key")?;

        // Idempotent re-provision: drop any prior key under this alias first.
        let _ = keystore().destroy_key(PUSH_IDENTITY_ALIAS);
        let private = RsaKey::import(
            PUSH_IDENTITY_ALIAS,
            1024,
            &key_der,
            KeystoreAccessRules {
                signature_padding: vec![KeystorePadding::PKCS1],
                digests: vec![KeystoreDigest::Sha1],
                can_sign: true,
                ..Default::default()
            },
        )
        .map_err(|e| anyhow!("importing push identity key failed: {e:?}"))?;

        let state = APSState {
            token: None,
            keypair: Some(KeyPairNew { cert: cert_der, private }),
        };
        save_plist(&self.paths.aps_state(), &state)?;

        // Consume the inputs so provisioning runs exactly once.
        let _ = fs::rename(&cert_path, cert_path.with_extension("der.imported"));
        let _ = fs::rename(&key_path, key_path.with_extension("der.imported"));
        info!("push identity provisioned; Albert activation will be skipped on connect");
        Ok(())
    }

    pub async fn ensure_aps_connection(&self) -> Result<APSConnection> {
        if let Some(conn) = self.aps_conn.lock().await.clone() {
            return Ok(conn);
        }
        let relay = self
            .relay_config
            .lock()
            .await
            .clone()
            .ok_or_else(|| anyhow!("Validation Relay must be configured first"))?;

        self.maybe_provision_push_identity()?;
        let saved_state: Option<APSState> = load_plist(&self.paths.aps_state());
        let (conn, err) = APSConnectionResource::new(relay as Arc<dyn OSConfig>, saved_state).await;
        if let Some(e) = err {
            warn!("APS connection returned initial warning: {e}");
        }
        let aps_state = conn.state.read().await.clone();
        save_plist(&self.paths.aps_state(), &aps_state)?;
        *self.aps_conn.lock().await = Some(conn.clone());
        Ok(conn)
    }

    pub async fn sign_in_apple(&self, email: String, password: String) -> Result<AuthState> {
        let relay = self
            .relay_config
            .lock()
            .await
            .clone()
            .ok_or_else(|| anyhow!("Configure your iPhone Validation Relay before signing in"))?;

        let conn = self.ensure_aps_connection().await?;
        let aps_state = conn.state.read().await.clone();
        let gsa_info = relay.get_gsa_config(&aps_state, true);
        let anisette_path = self.paths.root.join("anisette.json");
        let anisette = default_provider(gsa_info.clone(), anisette_path);

        let account_path = self.paths.account_state();
        let email_clone = email.trim().to_string();
        let relay_host = relay.host.clone();
        let mut account = AppleAccount::new_with_anisette(
            gsa_info,
            anisette.clone(),
            None,
            Box::new(move |persisted| {
                let stored = StoredAccountData {
                    email: email_clone.clone(),
                    relay_host: relay_host.clone(),
                    persisted_json: serde_json::to_string(persisted).ok(),
                    registered_handles: Vec::new(),
                };
                if let Err(e) = save_json(&account_path, &stored) {
                    warn!("Failed to persist account data: {e}");
                }
            }),
        )
        .map_err(|e| anyhow!("Failed to initialize Apple account client: {e:?}"))?;

        *self.auth_state.lock().await = AuthState::SigningIn;
        *self.pending_email.lock().await = Some(email.trim().to_string());
        *self.pending_anisette.lock().await = Some(anisette);

        let login_state = account
            // rustpush expects the SHA-256 of the password, not the password itself.
            .login_email_pass(email.trim(), &openssl::sha::sha256(password.as_bytes()))
            .await
            .map_err(|e| anyhow!("Apple ID sign-in failed: {e}"))?;

        self.handle_login_state(account, login_state).await
    }

    pub async fn submit_two_factor(&self, code: String) -> Result<AuthState> {
        let mut account = self
            .pending_account
            .lock()
            .await
            .take()
            .ok_or_else(|| anyhow!("No pending Apple ID 2FA login"))?;

        let clean_code = code.trim().to_string();
        let sms_body = self.pending_sms_verify.lock().await.take();

        let next_state = if let Some(body) = sms_body {
            account
                .verify_sms_2fa(clean_code, body)
                .await
                .map_err(|e| anyhow!("SMS 2FA verification failed: {e:?}"))?
        } else {
            account
                .verify_2fa(clean_code)
                .await
                .map_err(|e| anyhow!("2FA verification failed: {e:?}"))?
        };

        self.handle_login_state(account, next_state).await
    }

    async fn handle_login_state(
        &self,
        account: AppleAccount<DefaultAnisetteProvider>,
        state: LoginState,
    ) -> Result<AuthState> {
        match state {
            LoginState::LoggedIn => {
                info!("Apple ID authenticated; fetching IDS delegate tokens...");
                let relay = self
                    .relay_config
                    .lock()
                    .await
                    .clone()
                    .ok_or_else(|| anyhow!("Missing RelayConfig"))?;

                let delegates = login_apple_delegates(
                    &account,
                    None,
                    relay.as_ref(),
                    &[LoginDelegate::IDS, LoginDelegate::MobileMe],
                )
                .await
                .context("Failed to obtain Apple IDS delegates")?;

                let ids_delegate = delegates
                    .ids
                    .ok_or_else(|| anyhow!("Apple did not return an IDS delegate token"))?;

                let user = authenticate_apple(ids_delegate, relay.as_ref())
                    .await
                    .context("Failed to authenticate user with Apple IDS")?;

                *self.ids_users.lock().await = vec![user];
                save_plist(&self.paths.ids_users(), &*self.ids_users.lock().await)?;

                self.register_ids().await
            }
            LoginState::NeedsDevice2FA => {
                let next = account
                    .send_2fa_to_devices()
                    .await
                    .map_err(|e| anyhow!("Failed to trigger device 2FA: {e:?}"))?;
                *self.pending_account.lock().await = Some(account);
                match next {
                    LoginState::Needs2FAVerification => {
                        let st = AuthState::NeedsTwoFactor {
                            trusted_phones: Vec::new(),
                            detail: "Enter the 6-digit code sent to your trusted Apple device.".to_string(),
                        };
                        *self.auth_state.lock().await = st.clone();
                        Ok(st)
                    }
                    other => Box::pin(self.handle_login_state(
                        self.pending_account.lock().await.take().unwrap(),
                        other,
                    ))
                    .await,
                }
            }
            LoginState::Needs2FAVerification => {
                *self.pending_account.lock().await = Some(account);
                let st = AuthState::NeedsTwoFactor {
                    trusted_phones: Vec::new(),
                    detail: "Enter the 6-digit Apple verification code.".to_string(),
                };
                *self.auth_state.lock().await = st.clone();
                Ok(st)
            }
            LoginState::NeedsSMS2FA => {
                let extras = account
                    .get_auth_extras()
                    .await
                    .map_err(|e| anyhow!("Failed to fetch trusted phone numbers: {e:?}"))?;
                let phones: Vec<TrustedPhone> = extras
                    .trusted_phone_numbers
                    .into_iter()
                    .map(|p| TrustedPhone {
                        id: p.id,
                        obfuscated_number: p.number_with_dial_code,
                    })
                    .collect();
                *self.pending_account.lock().await = Some(account);
                let st = AuthState::NeedsTwoFactor {
                    trusted_phones: phones,
                    detail: "Enter the SMS verification code sent to your trusted phone.".to_string(),
                };
                *self.auth_state.lock().await = st.clone();
                Ok(st)
            }
            LoginState::NeedsSMS2FAVerification(body) => {
                *self.pending_sms_verify.lock().await = Some(body);
                *self.pending_account.lock().await = Some(account);
                let st = AuthState::NeedsTwoFactor {
                    trusted_phones: Vec::new(),
                    detail: "Enter the SMS verification code.".to_string(),
                };
                *self.auth_state.lock().await = st.clone();
                Ok(st)
            }
            LoginState::NeedsExtraStep(step) => {
                Err(anyhow!("Apple requires an additional verification step: {step}"))
            }
            LoginState::NeedsLogin => Err(anyhow!("Apple ID credentials were rejected")),
        }
    }

    pub async fn register_ids(&self) -> Result<AuthState> {
        let relay = self
            .relay_config
            .lock()
            .await
            .clone()
            .ok_or_else(|| anyhow!("Configure Validation Relay first"))?;

        let conn = self.ensure_aps_connection().await?;
        let aps_state = conn.state.read().await.clone();

        let identity = {
            let mut lock = self.ngm_identity.lock().await;
            if let Some(id) = lock.clone() {
                id
            } else {
                let fresh = IDSNGMIdentity::new()
                    .context("Failed to generate IDS NGM identity")?;
                let bytes = fresh
                    .save("facenative-ngm")
                    .context("Failed to serialize IDS NGM identity")?;
                fs::write(self.paths.ngm_identity(), bytes)?;
                *lock = Some(fresh.clone());
                fresh
            }
        };

        let mut users = self.ids_users.lock().await;
        if users.is_empty() {
            return Err(anyhow!("No authenticated Apple ID user found; sign in first"));
        }

        *self.auth_state.lock().await = AuthState::RegisteringIds;
        info!("Registering FaceTime services (FACETIME_SERVICE + VIDEO_SERVICE) with Apple IDS...");
        register(
            relay.as_ref(),
            &aps_state,
            &[&FACETIME_SERVICE, &VIDEO_SERVICE],
            &mut users,
            &identity,
        )
        .await
        .context("Apple IDS FaceTime registration failed")?;

        save_plist(&self.paths.ids_users(), &*users)?;
        let mut handles: Vec<String> = users
            .iter()
            .flat_map(|u| u.registration.values())
            .flat_map(|r| r.handles.clone())
            .collect();
        handles.sort();
        handles.dedup();

        let state = AuthState::Registered {
            handles: handles.clone(),
            relay_host: relay.host.clone(),
        };
        *self.auth_state.lock().await = state.clone();

        if let Some(mut stored) = load_json::<StoredAccountData>(&self.paths.account_state()) {
            stored.registered_handles = handles;
            let _ = save_json(&self.paths.account_state(), &stored);
        }

        Ok(state)
    }

    pub async fn get_status(&self) -> AuthState {
        self.auth_state.lock().await.clone()
    }
}
