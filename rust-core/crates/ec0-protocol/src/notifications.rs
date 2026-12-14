//! Feature 6: Smart Per-App Notification Routing, Thread Grouping & Inline Quick Actions.
//!
//! Manages per-app mute/focus-bypass rules, automatic 2FA OTP extraction, conversation
//! thread grouping, avatar/inline-image metadata, and validated quick actions
//! (`mark_read`, `archive`, `delete`, `reply`, `dismiss`).

use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap, VecDeque};

use crate::extract_otp_code;

pub const MAX_NOTIFICATIONS_RETAINED: usize = 200;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum NotificationPriority {
    Low,
    Default,
    High,
    Urgent,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum NotificationActionKind {
    MarkRead,
    Archive,
    Delete,
    Reply,
    Open,
    Custom,
}

impl NotificationActionKind {
    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "mark_read" | "markread" | "read" => Some(Self::MarkRead),
            "archive" => Some(Self::Archive),
            "delete" | "trash" => Some(Self::Delete),
            "reply" => Some(Self::Reply),
            "open" => Some(Self::Open),
            "custom" => Some(Self::Custom),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct NotificationAction {
    pub id: String,
    pub label: String,
    pub kind: NotificationActionKind,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct NotificationRoutingRule {
    pub package_name: String,
    pub muted: bool,
    pub allow_during_focus: bool,
    pub auto_extract_otp: bool,
    pub priority: NotificationPriority,
}

impl NotificationRoutingRule {
    pub fn default_for(package_name: impl Into<String>) -> Self {
        Self {
            package_name: package_name.into(),
            muted: false,
            allow_during_focus: false,
            auto_extract_otp: true,
            priority: NotificationPriority::Default,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct RelayedNotification {
    pub id: String,
    pub app_package: String,
    pub app_name: String,
    pub thread_key: String,
    pub title: String,
    pub body: String,
    pub timestamp_ms: u64,
    pub can_reply: bool,
    pub otp_code: Option<String>,
    pub avatar_sha256: Option<String>,
    pub has_inline_image: bool,
    pub actions: Vec<NotificationAction>,
    pub source_device: String,
    pub dismissed: bool,
    pub read: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct NotificationThreadSummary {
    pub app_package: String,
    pub app_name: String,
    pub thread_key: String,
    pub latest_id: String,
    pub latest_title: String,
    pub latest_body: String,
    pub latest_timestamp_ms: u64,
    pub unread_count: usize,
    pub can_reply: bool,
    pub latest_otp: Option<String>,
    pub actions: Vec<NotificationAction>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RouteDisposition {
    Delivered,
    SuppressedMutedApp,
    SuppressedFocusMode,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ActionDispatchReceipt {
    pub notification_id: String,
    pub source_device: String,
    pub app_package: String,
    pub action_kind: NotificationActionKind,
    pub action_id: Option<String>,
    pub reply_text: Option<String>,
}

#[derive(Debug, Clone)]
pub struct NotificationRouter {
    rules: HashMap<String, NotificationRoutingRule>,
    items: VecDeque<RelayedNotification>,
    capacity: usize,
}

impl Default for NotificationRouter {
    fn default() -> Self {
        Self::new(MAX_NOTIFICATIONS_RETAINED)
    }
}

impl NotificationRouter {
    pub fn new(capacity: usize) -> Self {
        let cap = capacity.clamp(10, 500);
        Self {
            rules: HashMap::new(),
            items: VecDeque::with_capacity(cap),
            capacity: cap,
        }
    }

    pub fn set_rule(&mut self, rule: NotificationRoutingRule) -> Result<(), &'static str> {
        if !is_valid_package_name(&rule.package_name) {
            return Err("Invalid Android package name");
        }
        self.rules.insert(rule.package_name.clone(), rule);
        Ok(())
    }

    pub fn remove_rule(&mut self, package_name: &str) -> bool {
        self.rules.remove(package_name).is_some()
    }

    pub fn rules(&self) -> Vec<NotificationRoutingRule> {
        let mut out: Vec<_> = self.rules.values().cloned().collect();
        out.sort_by(|a, b| a.package_name.cmp(&b.package_name));
        out
    }

    /// Evaluates per-app routing rules and active Focus Mode (`"off"`, `"dnd"`, `"work"`, `"meeting"`, `"sleep"`),
    /// extracts OTP codes when enabled, and ingests the notification into the thread-grouped store.
    pub fn ingest(
        &mut self,
        mut notif: RelayedNotification,
        active_focus_mode: &str,
    ) -> RouteDisposition {
        let rule = self
            .rules
            .get(&notif.app_package)
            .cloned()
            .unwrap_or_else(|| NotificationRoutingRule::default_for(notif.app_package.clone()));

        if rule.auto_extract_otp && notif.otp_code.is_none() {
            notif.otp_code = extract_otp_code(&notif.title, &notif.body);
        }
        if notif.thread_key.trim().is_empty() {
            notif.thread_key = notif.title.clone();
        }

        let focus_active = active_focus_mode != "off";
        let disposition = if rule.muted {
            RouteDisposition::SuppressedMutedApp
        } else if focus_active
            && !rule.allow_during_focus
            && rule.priority != NotificationPriority::Urgent
        {
            RouteDisposition::SuppressedFocusMode
        } else {
            RouteDisposition::Delivered
        };

        // Always record non-muted notifications in history (suppressed during focus stay quietly accessible),
        // while muted-app notifications are dropped cleanly.
        if disposition != RouteDisposition::SuppressedMutedApp {
            if let Some(pos) = self.items.iter().position(|n| n.id == notif.id) {
                self.items.remove(pos);
            }
            if self.items.len() >= self.capacity {
                self.items.pop_back();
            }
            self.items.push_front(notif);
        }

        disposition
    }

    pub fn list_active(&self, limit: usize) -> Vec<RelayedNotification> {
        self.items
            .iter()
            .filter(|n| !n.dismissed)
            .take(limit.clamp(1, self.capacity))
            .cloned()
            .collect()
    }

    pub fn unread_count(&self) -> usize {
        self.items.iter().filter(|n| !n.dismissed && !n.read).count()
    }

    /// Groups active notifications by `(app_package, thread_key)` ordered by most recent message.
    pub fn list_threads(&self, limit: usize) -> Vec<NotificationThreadSummary> {
        let mut grouped: BTreeMap<(String, String), NotificationThreadSummary> = BTreeMap::new();
        for n in self.items.iter().filter(|n| !n.dismissed) {
            let key = (n.app_package.clone(), n.thread_key.clone());
            grouped
                .entry(key)
                .and_modify(|summary| {
                    if !n.read {
                        summary.unread_count += 1;
                    }
                    if n.timestamp_ms > summary.latest_timestamp_ms {
                        summary.latest_id = n.id.clone();
                        summary.latest_title = n.title.clone();
                        summary.latest_body = n.body.clone();
                        summary.latest_timestamp_ms = n.timestamp_ms;
                        summary.can_reply = n.can_reply;
                        if n.otp_code.is_some() {
                            summary.latest_otp = n.otp_code.clone();
                        }
                        summary.actions = n.actions.clone();
                    } else if summary.latest_otp.is_none() && n.otp_code.is_some() {
                        summary.latest_otp = n.otp_code.clone();
                    }
                })
                .or_insert_with(|| NotificationThreadSummary {
                    app_package: n.app_package.clone(),
                    app_name: n.app_name.clone(),
                    thread_key: n.thread_key.clone(),
                    latest_id: n.id.clone(),
                    latest_title: n.title.clone(),
                    latest_body: n.body.clone(),
                    latest_timestamp_ms: n.timestamp_ms,
                    unread_count: usize::from(!n.read),
                    can_reply: n.can_reply,
                    latest_otp: n.otp_code.clone(),
                    actions: n.actions.clone(),
                });
        }
        let mut out: Vec<_> = grouped.into_values().collect();
        out.sort_by_key(|a| std::cmp::Reverse(a.latest_timestamp_ms));
        out.truncate(limit.clamp(1, self.capacity));
        out
    }

    pub fn dismiss(&mut self, notification_id: &str) -> bool {
        if let Some(item) = self.items.iter_mut().find(|n| n.id == notification_id) {
            item.dismissed = true;
            item.read = true;
            return true;
        }
        false
    }

    /// Triggers an inline quick action (`mark_read`, `archive`, `delete`, `reply`, `open`, `custom`)
    /// and returns a validated wire dispatch receipt for the source Android device.
    pub fn trigger_action(
        &mut self,
        notification_id: &str,
        kind: NotificationActionKind,
        action_id: Option<&str>,
        reply_text: Option<&str>,
    ) -> Result<ActionDispatchReceipt, String> {
        let item = self
            .items
            .iter_mut()
            .find(|n| n.id == notification_id && !n.dismissed)
            .ok_or_else(|| format!("Notification '{notification_id}' not found or already dismissed"))?;

        if kind == NotificationActionKind::Reply {
            if !item.can_reply {
                return Err("Notification does not support inline reply".to_string());
            }
            let text = reply_text.map(str::trim).unwrap_or("");
            if text.is_empty() || text.len() > 2000 {
                return Err("Reply text must be 1..=2000 characters".to_string());
            }
        }

        let matched_action_id = if let Some(explicit_id) = action_id {
            if !item.actions.is_empty() && !item.actions.iter().any(|a| a.id == explicit_id) {
                return Err(format!(
                    "Action ID '{explicit_id}' is not advertised by notification '{notification_id}'"
                ));
            }
            Some(explicit_id.to_string())
        } else {
            item.actions
                .iter()
                .find(|a| a.kind == kind)
                .map(|a| a.id.clone())
        };

        match kind {
            NotificationActionKind::MarkRead => {
                item.read = true;
            }
            NotificationActionKind::Archive | NotificationActionKind::Delete => {
                item.read = true;
                item.dismissed = true;
            }
            NotificationActionKind::Reply => {
                item.read = true;
            }
            NotificationActionKind::Open | NotificationActionKind::Custom => {}
        }

        Ok(ActionDispatchReceipt {
            notification_id: item.id.clone(),
            source_device: item.source_device.clone(),
            app_package: item.app_package.clone(),
            action_kind: kind,
            action_id: matched_action_id,
            reply_text: reply_text.map(|s| s.trim().to_string()),
        })
    }
}

pub fn is_valid_package_name(pkg: &str) -> bool {
    pkg.len() >= 3
        && pkg.len() <= 160
        && pkg.contains('.')
        && !pkg.starts_with('.')
        && !pkg.ends_with('.')
        && pkg
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_')
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_notif(id: &str, pkg: &str, thread: &str, body: &str, ts: u64) -> RelayedNotification {
        RelayedNotification {
            id: id.into(),
            app_package: pkg.into(),
            app_name: "Messages".into(),
            thread_key: thread.into(),
            title: thread.into(),
            body: body.into(),
            timestamp_ms: ts,
            can_reply: true,
            otp_code: None,
            avatar_sha256: Some("abc123".into()),
            has_inline_image: false,
            actions: vec![
                NotificationAction {
                    id: "act_read".into(),
                    label: "Mark as Read".into(),
                    kind: NotificationActionKind::MarkRead,
                },
                NotificationAction {
                    id: "act_archive".into(),
                    label: "Archive".into(),
                    kind: NotificationActionKind::Archive,
                },
            ],
            source_device: "pixel-9".into(),
            dismissed: false,
            read: false,
        }
    }

    #[test]
    fn routes_per_app_rules_groups_threads_and_dispatches_quick_actions() {
        let mut router = NotificationRouter::default();
        router
            .set_rule(NotificationRoutingRule {
                package_name: "com.noisy.game".into(),
                muted: true,
                allow_during_focus: false,
                auto_extract_otp: false,
                priority: NotificationPriority::Low,
            })
            .unwrap();
        router
            .set_rule(NotificationRoutingRule {
                package_name: "com.google.android.apps.messaging".into(),
                muted: false,
                allow_during_focus: true,
                auto_extract_otp: true,
                priority: NotificationPriority::High,
            })
            .unwrap();

        assert_eq!(
            router.ingest(
                sample_notif("n0", "com.noisy.game", "Promo", "Claim coins!", 100),
                "off"
            ),
            RouteDisposition::SuppressedMutedApp
        );
        assert_eq!(
            router.ingest(
                sample_notif(
                    "n1",
                    "com.google.android.apps.messaging",
                    "Bank",
                    "Your verification code is 552-901",
                    200
                ),
                "work"
            ),
            RouteDisposition::Delivered
        );
        assert_eq!(
            router.ingest(
                sample_notif(
                    "n2",
                    "com.google.android.apps.messaging",
                    "Bank",
                    "Login detected from Arch Linux",
                    300
                ),
                "work"
            ),
            RouteDisposition::Delivered
        );

        let threads = router.list_threads(10);
        assert_eq!(threads.len(), 1);
        assert_eq!(threads[0].unread_count, 2);
        assert_eq!(threads[0].latest_id, "n2");
        assert_eq!(threads[0].latest_otp.as_deref(), Some("552901"));

        let receipt = router
            .trigger_action("n2", NotificationActionKind::Archive, None, None)
            .unwrap();
        assert_eq!(receipt.action_id.as_deref(), Some("act_archive"));
        assert_eq!(router.unread_count(), 1);
    }
}
