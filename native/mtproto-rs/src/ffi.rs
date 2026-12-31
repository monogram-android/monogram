use crate::{UpdateBatchDto, UpdateDrainDto};

#[cfg(target_os = "android")]
#[allow(unsafe_code)]
#[jni::jni_mangle("org.monogram.mtproto.MtprotoNativeLoader")]
pub extern "system" fn init_platform_verifier<'caller>(
    mut unowned_env: jni::EnvUnowned<'caller>,
    _this: jni::objects::JObject<'caller>,
    context: jni::objects::JObject<'caller>,
) {
    unowned_env
        .with_env(|env| rustls_platform_verifier::android::init_with_env(env, context))
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>();
}

use crate::lottie;
use crate::qr;
use crate::vpx;
use crate::waveform;
use crate::{
    AuthCodeSent, AuthSignedIn, BotCallbackAnswerDto, ChatDto, ContactsSearchDto, DeviceSessionDto,
    DialogsPageDto, DiscussionDto, FolderDto, ForumTopicsPageDto, GlobalMessageSearchDto,
    InlineBotResultsDto, InstantViewDto, JoinChatDto, LottieSize, MessageDto, MessagesPageDto,
    MtprotoError, NotifyExceptionDto, NotifySettingsDto, OutboxReadDto, PollVotersDto, ProfileDto,
    QrLoginDto, ReactionChoiceDto, ReactionPeersDto, ReadParticipantsDto, ReadReceiptConfigDto,
    ResolvedPeerDto, SavedGifDto, StickerCatalogDto, StickerListDto, StickerPackDto,
    UpdatesStateDto, UploadItemDto, VpxAlphaFrame, VpxFrame, WallpaperCatalogDto,
};
use mono_proto_media as proto_media;
use mono_proto_messages as proto_messages;
use mono_proto_observability as proto_observability;
use mono_proto_runtime as proto_runtime;
use mono_proto_socket as proto_socket;

#[uniffi::export]
pub fn passkeys_enabled(handle: u64) -> Result<bool, MtprotoError> {
    mono_proto_client::passkeys::passkeys_enabled(handle)
}

#[uniffi::export]
pub fn init_passkey_login(handle: u64) -> Result<crate::PasskeyLoginOptionsDto, MtprotoError> {
    mono_proto_client::passkeys::init_passkey_login(handle)
}

#[uniffi::export]
pub fn finish_passkey_login(
    handle: u64,
    credential: crate::PasskeyCredentialDto,
    dc_id: i32,
    auth_key_id: i64,
) -> Result<AuthSignedIn, MtprotoError> {
    mono_proto_client::passkeys::finish_passkey_login(handle, credential, dc_id, auth_key_id)
}

#[uniffi::export]
pub fn init_passkey_registration(handle: u64) -> Result<String, MtprotoError> {
    mono_proto_client::passkeys::init_passkey_registration(handle)
}

#[uniffi::export]
pub fn register_passkey(
    handle: u64,
    credential: crate::PasskeyCredentialDto,
) -> Result<crate::PasskeyDto, MtprotoError> {
    mono_proto_client::passkeys::register_passkey(handle, credential)
}

#[uniffi::export]
pub fn get_passkeys(handle: u64) -> Result<Vec<crate::PasskeyDto>, MtprotoError> {
    mono_proto_client::passkeys::get_passkeys(handle)
}

#[uniffi::export]
pub fn delete_passkey(handle: u64, id: String) -> Result<bool, MtprotoError> {
    mono_proto_client::passkeys::delete_passkey(handle, id)
}

#[uniffi::export]
pub fn export_login_token(handle: u64) -> Result<QrLoginDto, MtprotoError> {
    mono_proto_client::auth::export_login_token(handle)
}

#[uniffi::export]
pub fn poll_login_token(handle: u64) -> Result<bool, MtprotoError> {
    mono_proto_client::auth::poll_login_token(handle)
}

#[uniffi::export]
pub fn get_device_sessions(handle: u64) -> Result<Vec<DeviceSessionDto>, MtprotoError> {
    mono_proto_client::auth::get_device_sessions(handle)
}

#[uniffi::export]
pub fn accept_login_token(handle: u64, token: Vec<u8>) -> Result<DeviceSessionDto, MtprotoError> {
    mono_proto_client::auth::accept_login_token(handle, token)
}

#[uniffi::export]
pub fn revoke_device_session(handle: u64, hash: i64) -> Result<(), MtprotoError> {
    mono_proto_client::auth::revoke_device_session(handle, hash)
}

#[uniffi::export]
pub fn get_wallpapers(handle: u64, hash: i64) -> Result<WallpaperCatalogDto, MtprotoError> {
    mono_proto_client::extras::get_wallpapers(handle, hash)
}

#[uniffi::export]
pub fn get_web_page(handle: u64, url: String, hash: i32) -> Result<InstantViewDto, MtprotoError> {
    mono_proto_client::extras::get_web_page(handle, url, hash)
}

#[uniffi::export]
pub fn get_web_page_preview(handle: u64, message: String) -> Result<InstantViewDto, MtprotoError> {
    mono_proto_client::extras::get_web_page_preview(handle, message)
}

#[uniffi::export]
pub fn download_wallpaper(
    handle: u64,
    id: i64,
    access_hash: i64,
    dest_path: String,
) -> Result<String, MtprotoError> {
    mono_proto_client::media_download::download_wallpaper(handle, id, access_hash, dest_path)
}

#[uniffi::export]
pub fn create_request_control() -> u64 {
    proto_runtime::request_control::create()
}
#[uniffi::export]
pub fn bind_request_control(id: u64) -> u64 {
    proto_runtime::request_control::bind(id)
}
#[uniffi::export]
pub fn cancel_request_control(id: u64) {
    proto_runtime::request_control::cancel(id);
}
#[uniffi::export]
pub fn release_request_control(id: u64) {
    proto_runtime::request_control::release(id);
}

#[uniffi::export]
pub fn promote_request_control(id: u64, class: i32) {
    let class = match class {
        0 => proto_runtime::scheduler::RequestClass::InteractiveRead,
        1 => proto_runtime::scheduler::RequestClass::BackgroundRead,
        2 | 5 | 6 | 7 => proto_runtime::scheduler::RequestClass::InteractiveMedia,
        3 => proto_runtime::scheduler::RequestClass::BackgroundMedia,
        4 => proto_runtime::scheduler::RequestClass::InteractiveWrite,
        _ => return,
    };
    proto_runtime::request_control::promote(id, class);
}

/// 0 interactive read, 1 background read, 2 interactive media, 3 background media,
/// 4 interactive write, 5 ordinary media, 6 visible media, 7 user media.
#[uniffi::export]
pub fn set_dispatch_class(class: i32) {
    proto_media::profile::set_request_profile(match class {
        3 => Some(proto_runtime::transfer_window::DownloadProfile::Background),
        5 => Some(proto_runtime::transfer_window::DownloadProfile::Ordinary),
        6 => Some(proto_runtime::transfer_window::DownloadProfile::Visible),
        7 => Some(proto_runtime::transfer_window::DownloadProfile::User),
        _ => None,
    });
    let class = match class {
        0 => proto_runtime::scheduler::RequestClass::InteractiveRead,
        1 => proto_runtime::scheduler::RequestClass::BackgroundRead,
        2 | 5 | 6 | 7 => proto_runtime::scheduler::RequestClass::InteractiveMedia,
        3 => proto_runtime::scheduler::RequestClass::BackgroundMedia,
        4 => proto_runtime::scheduler::RequestClass::InteractiveWrite,
        _ => proto_runtime::scheduler::RequestClass::InteractiveRead,
    };
    proto_runtime::scheduler::set_current_class(class);
}

/// Media lanes and in-flight download parts, each clamped to 1..=8.
#[uniffi::export]
pub fn set_download_concurrency(lanes: i32, parts: i32) {
    let lanes = lanes.max(1) as usize;
    proto_runtime::scheduler::set_active_media_lanes(lanes);
    mono_proto_client::registry::visit_policies(|policy| policy.follow_media_lanes(lanes));
    mono_proto_client::lanes::set_pipeline_parts(parts.max(1) as usize);
}

#[uniffi::export]
pub fn set_file_part_kib(kib: i32) {
    let bytes = proto_runtime::transfer_policy::normalize_file_part_kib(kib);
    let kib = if bytes == proto_messages::upload_rpc::FILE_PART_FAST {
        512
    } else {
        32
    };
    proto_runtime::transfer_policy::default_policy().assign_file_part_kib(kib);
    mono_proto_client::registry::visit_policies(|policy| policy.follow_file_part_kib(kib));
}

#[uniffi::export]
pub fn set_download_chunk_kib(kib: i32) {
    let size = proto_runtime::transfer_policy::normalize_chunk(kib.checked_mul(1024).unwrap_or(0));
    proto_runtime::transfer_policy::default_policy().assign_chunk_size(size);
    mono_proto_client::registry::visit_policies(|policy| policy.follow_chunk_size(size));
}

#[uniffi::export(callback_interface)]
pub trait DownloadProgressListener: Send + Sync {
    fn on_progress(&self, path: String, downloaded: i64, total: i64);
}

#[uniffi::export]
pub fn set_download_progress_listener(listener: Box<dyn DownloadProgressListener>) {
    let listener: std::sync::Arc<dyn DownloadProgressListener> = std::sync::Arc::from(listener);
    let callback: proto_runtime::transfer_policy::ProgressCallback =
        std::sync::Arc::new(move |path: &str, downloaded: i64, total: i64| {
            listener.on_progress(path.to_string(), downloaded, total);
        });
    let progress = Some(callback);
    proto_runtime::transfer_policy::default_policy().assign_progress(progress.clone());
    mono_proto_client::registry::visit_policies(|policy| policy.follow_progress(&progress));
}

#[uniffi::export]
pub fn download_chunk_kib() -> i32 {
    proto_runtime::transfer_policy::current().chunk_size() / 1024
}

#[uniffi::export]
pub fn download_concurrency() -> Vec<i32> {
    vec![
        proto_runtime::scheduler::active_media_lanes() as i32,
        mono_proto_client::lanes::pipeline_parts() as i32,
    ]
}

/// Netcode timing spans on/off; off by default.
#[uniffi::export]
pub fn perf_set_enabled(enabled: bool) {
    proto_observability::perf::set_enabled(enabled);
}

/// JSON timing snapshot; `reset` clears the window.
#[uniffi::export]
pub fn perf_snapshot(reset: bool) -> String {
    proto_observability::perf::snapshot_json(reset)
}
#[uniffi::export]
pub fn library_version() -> String {
    format!(
        "monogram-mtproto/{}; mono-proto-impl; layer {}",
        env!("CARGO_PKG_VERSION"),
        mono_proto::LATEST_API_LAYER
    )
}

#[uniffi::export]
pub fn api_layer() -> u32 {
    mono_proto::LATEST_API_LAYER
}

#[uniffi::export]
pub fn set_init_connection_info(info: crate::InitConnectionInfo) {
    crate::api_invoke::set_init_connection_info(info);
}

#[uniffi::export]
pub fn create_client(api_id: i32, api_hash: String, session_path: String) -> u64 {
    crate::api_invoke::initialize();
    mono_proto_client::construct::create_client(api_id, api_hash, session_path)
}

#[uniffi::export]
pub fn create_encrypted_client(
    api_id: i32,
    api_hash: String,
    session_path: String,
    key: Vec<u8>,
) -> Result<u64, MtprotoError> {
    crate::api_invoke::initialize();
    mono_proto_client::construct::create_encrypted_client(api_id, api_hash, session_path, key)
}

#[uniffi::export]
pub fn set_proxy(
    kind: String,
    host: String,
    port: u16,
    username: Option<String>,
    password: Option<String>,
    secret: Vec<u8>,
) -> Result<(), MtprotoError> {
    let kind = match kind.to_ascii_lowercase().as_str() {
        "socks5" => mono_proto_socket::ProxyKind::Socks5,
        "http" => mono_proto_socket::ProxyKind::Http,
        "https" => mono_proto_socket::ProxyKind::Https,
        "mtproto" => mono_proto_socket::ProxyKind::Mtproto,
        _ => return Err(MtprotoError::Message("unsupported proxy type".into())),
    };
    let parsed = mono_proto_socket::ProxyConfig::decode_mtproto_secret(&secret)
        .map_err(|error| MtprotoError::Message(error.to_string()))?;
    let (secret, fake_tls_domain) = match parsed {
        Some((key, domain)) => (Some(key), domain),
        None => (None, None),
    };
    proto_runtime::connection::tcp::set_proxy(Some(proto_socket::ProxyConfig {
        kind,
        host,
        port,
        username,
        password,
        secret,
        fake_tls_domain,
    }))
    .map_err(|e| MtprotoError::Message(e.to_string()))
}

#[uniffi::export]
pub fn ping_proxy(
    kind: String,
    host: String,
    port: u16,
    username: Option<String>,
    password: Option<String>,
    secret: Vec<u8>,
) -> Result<i64, MtprotoError> {
    let kind = match kind.to_ascii_lowercase().as_str() {
        "socks5" => mono_proto_socket::ProxyKind::Socks5,
        "http" => mono_proto_socket::ProxyKind::Http,
        "https" => mono_proto_socket::ProxyKind::Https,
        "mtproto" => mono_proto_socket::ProxyKind::Mtproto,
        _ => return Err(MtprotoError::Message("unsupported proxy type".into())),
    };
    let parsed = mono_proto_socket::ProxyConfig::decode_mtproto_secret(&secret)
        .map_err(|error| MtprotoError::Message(error.to_string()))?;
    let (secret, fake_tls_domain) = match parsed {
        Some((key, domain)) => (Some(key), domain),
        None => (None, None),
    };
    proto_runtime::connection::tcp::probe_proxy(proto_socket::ProxyConfig {
        kind,
        host,
        port,
        username,
        password,
        secret,
        fake_tls_domain,
    })
    .map_err(|error| MtprotoError::Message(error.to_string()))
}

#[uniffi::export]
pub fn clear_proxy() -> Result<(), MtprotoError> {
    proto_runtime::connection::tcp::set_proxy(None)
        .map_err(|e| MtprotoError::Message(e.to_string()))
}

#[uniffi::export]
pub fn set_transport_mode(mode: String) -> Result<(), MtprotoError> {
    let mode = match mode.to_ascii_lowercase().as_str() {
        "padded_intermediate" | "padded-intermediate" | "mtproto" => {
            mono_proto_socket::TransportMode::PaddedIntermediate
        }
        "http" => mono_proto_socket::TransportMode::Http,
        _ => return Err(MtprotoError::Message("unsupported transport mode".into())),
    };
    proto_runtime::connection::tcp::set_transport_mode(mode);
    Ok(())
}
#[uniffi::export]
pub fn connect(handle: u64) -> Result<(), MtprotoError> {
    proto_observability::perf::span("connect").with(|| mono_proto_client::auth::connect(handle))
}

#[uniffi::export]
pub fn is_authorized(handle: u64) -> Result<bool, MtprotoError> {
    mono_proto_client::auth::is_authorized(handle)
}

#[uniffi::export]
pub fn destroy_client(handle: u64) {
    mono_proto_client::registry::destroy_client(handle)
}

#[uniffi::export]
pub fn update_lazy_sync_config(handle: u64, lazy: bool, exceptions: Vec<i64>) {
    mono_proto_client::config::update_lazy_sync_config(handle, lazy, exceptions);
}

#[uniffi::export]
pub fn client_exists(handle: u64) -> bool {
    mono_proto_client::registry::client_exists(handle)
}

#[uniffi::export]
pub fn client_api_id(handle: u64) -> i32 {
    mono_proto_client::access::client_api_id(handle)
}

#[uniffi::export]
pub fn set_client_test_dc(handle: u64, test: bool) -> Result<(), MtprotoError> {
    mono_proto_client::auth::set_client_test_dc(handle, test)
}

#[uniffi::export]
pub fn client_uses_test_dc(handle: u64) -> bool {
    mono_proto_client::access::client_uses_test_dc(handle)
}

#[uniffi::export]
pub fn send_auth_code(handle: u64, phone: String) -> Result<AuthCodeSent, MtprotoError> {
    mono_proto_client::auth::send_auth_code(handle, phone)
}

#[uniffi::export]
pub fn resend_auth_code(
    handle: u64,
    phone: String,
    phone_code_hash: String,
) -> Result<AuthCodeSent, MtprotoError> {
    mono_proto_client::auth::resend_auth_code(handle, phone, phone_code_hash)
}

#[uniffi::export]
pub fn sign_in(
    handle: u64,
    phone: String,
    phone_code_hash: String,
    phone_code: String,
) -> Result<AuthSignedIn, MtprotoError> {
    mono_proto_client::auth::sign_in(handle, phone, phone_code_hash, phone_code)
}

#[uniffi::export]
pub fn check_password(handle: u64, password: String) -> Result<AuthSignedIn, MtprotoError> {
    mono_proto_client::auth::check_password(handle, password)
}

#[uniffi::export]
pub fn logout(handle: u64) -> Result<(), MtprotoError> {
    mono_proto_client::auth::logout(handle)
}

#[uniffi::export]
pub fn get_chats(handle: u64) -> Result<Vec<ChatDto>, MtprotoError> {
    mono_proto_client::dispatch::get_chats(handle)
}

#[uniffi::export]
pub fn get_chats_page(handle: u64) -> Result<DialogsPageDto, MtprotoError> {
    mono_proto_client::dispatch::get_chats_page(handle)
}

#[uniffi::export]
pub fn get_folders(handle: u64) -> Result<Vec<FolderDto>, MtprotoError> {
    mono_proto_client::dispatch::get_folders(handle)
}

#[uniffi::export]
pub fn get_folder_dialogs(handle: u64, ids: Vec<i64>) -> Result<Vec<ChatDto>, MtprotoError> {
    if ids.is_empty() {
        return Ok(Vec::new());
    }
    mono_proto_client::dispatch::get_folder_dialogs(handle, &ids)
}

#[uniffi::export]
pub fn update_folder(handle: u64, folder: FolderDto) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::update_folder(handle, folder)
}

#[uniffi::export]
pub fn delete_folder(handle: u64, id: i32) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::delete_folder(handle, id)
}

#[uniffi::export]
pub fn update_folder_order(handle: u64, order: Vec<i32>) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::update_folder_order(handle, order)
}

#[uniffi::export]
pub fn get_history(handle: u64, chat_id: i64, limit: i32) -> Result<Vec<MessageDto>, MtprotoError> {
    mono_proto_client::dispatch::get_history(handle, chat_id, limit, 0, 0, 0)
}

#[uniffi::export]
pub fn get_message(
    handle: u64,
    chat_id: i64,
    message_id: i32,
) -> Result<Option<MessageDto>, MtprotoError> {
    mono_proto_client::extras::get_message(handle, chat_id, message_id)
}

#[uniffi::export]
pub fn get_history_page(
    handle: u64,
    chat_id: i64,
    limit: i32,
    offset_id: i32,
    offset_date: i32,
    add_offset: i32,
) -> Result<crate::HistoryPageDto, MtprotoError> {
    mono_proto_client::dispatch::get_history_page(
        handle,
        chat_id,
        limit,
        offset_id,
        offset_date,
        add_offset,
    )
    .map(Into::into)
}

#[uniffi::export]
pub fn get_replies(
    handle: u64,
    chat_id: i64,
    msg_id: i32,
    limit: i32,
    offset_id: i32,
    add_offset: i32,
) -> Result<Vec<MessageDto>, MtprotoError> {
    mono_proto_client::dispatch::get_replies(handle, chat_id, msg_id, limit, offset_id, add_offset)
}

#[uniffi::export]
pub fn get_newer_history_page(
    handle: u64,
    chat_id: i64,
    limit: i32,
    offset_id: i32,
) -> Result<crate::HistoryPageDto, MtprotoError> {
    mono_proto_client::dispatch::get_newer_history_page(handle, chat_id, limit, offset_id)
        .map(Into::into)
}

#[uniffi::export]
pub fn get_newer_replies_page(
    handle: u64,
    chat_id: i64,
    msg_id: i32,
    limit: i32,
    offset_id: i32,
) -> Result<crate::HistoryPageDto, MtprotoError> {
    mono_proto_client::dispatch::get_newer_replies_page(handle, chat_id, msg_id, limit, offset_id)
        .map(Into::into)
}

#[uniffi::export]
pub fn get_forum_topics(
    handle: u64,
    chat_id: i64,
    offset_date: i32,
    offset_id: i32,
    offset_topic: i32,
    limit: i32,
) -> Result<ForumTopicsPageDto, MtprotoError> {
    mono_proto_client::dispatch::get_forum_topics(
        handle,
        chat_id,
        offset_date,
        offset_id,
        offset_topic,
        limit,
    )
    .map(Into::into)
}

#[uniffi::export]
pub fn get_forum_topics_by_id(
    handle: u64,
    chat_id: i64,
    topic_ids: Vec<i32>,
) -> Result<ForumTopicsPageDto, MtprotoError> {
    mono_proto_client::dispatch::get_forum_topics_by_id(handle, chat_id, topic_ids).map(Into::into)
}

#[uniffi::export]
pub fn edit_forum_topic_hidden(
    handle: u64,
    chat_id: i64,
    topic_id: i32,
    hidden: bool,
) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::edit_forum_topic_hidden(handle, chat_id, topic_id, hidden)
}

#[uniffi::export]
pub fn load_more_chats(
    handle: u64,
    offset_date: i32,
    offset_id: i32,
    offset_peer_id: i64,
    folder_id: i32,
) -> Result<Vec<ChatDto>, MtprotoError> {
    mono_proto_client::dispatch::load_more_chats(
        handle,
        offset_date,
        offset_id,
        offset_peer_id,
        folder_id,
    )
}

#[uniffi::export]
pub fn load_more_chats_page(
    handle: u64,
    offset_date: i32,
    offset_id: i32,
    offset_peer_id: i64,
    folder_id: i32,
) -> Result<DialogsPageDto, MtprotoError> {
    mono_proto_client::dispatch::load_more_chats_page(
        handle,
        offset_date,
        offset_id,
        offset_peer_id,
        folder_id,
    )
}

#[uniffi::export]
pub fn search_messages(
    handle: u64,
    chat_id: i64,
    query: String,
    limit: i32,
) -> Result<Vec<MessageDto>, MtprotoError> {
    mono_proto_client::dispatch::search_messages(handle, chat_id, query, limit)
}

#[uniffi::export]
pub fn search_messages_filtered(
    handle: u64,
    chat_id: i64,
    query: String,
    filter: String,
    offset_id: i32,
    add_offset: i32,
    limit: i32,
) -> Result<Vec<MessageDto>, MtprotoError> {
    mono_proto_client::dispatch::search_messages_filtered(
        handle, chat_id, query, filter, offset_id, add_offset, limit,
    )
}

#[uniffi::export]
pub fn search_messages_page(
    handle: u64,
    chat_id: i64,
    query: String,
    filter: String,
    offset_id: i32,
    add_offset: i32,
    limit: i32,
) -> Result<MessagesPageDto, MtprotoError> {
    mono_proto_client::dispatch::search_messages_page(
        handle, chat_id, query, filter, offset_id, add_offset, limit,
    )
}

#[uniffi::export]
pub fn contacts_search(
    handle: u64,
    query: String,
    limit: i32,
) -> Result<ContactsSearchDto, MtprotoError> {
    mono_proto_client::dispatch::contacts_search(handle, query, limit)
}

#[uniffi::export]
pub fn search_global(
    handle: u64,
    query: String,
    offset_rate: i32,
    offset_peer_id: i64,
    offset_id: i32,
    limit: i32,
    folder_id: i32,
) -> Result<GlobalMessageSearchDto, MtprotoError> {
    mono_proto_client::dispatch::search_global(
        handle,
        query,
        offset_rate,
        offset_peer_id,
        offset_id,
        limit,
        folder_id,
    )
}

#[uniffi::export]
pub fn get_pinned_messages(
    handle: u64,
    chat_id: i64,
    limit: i32,
) -> Result<Vec<MessageDto>, MtprotoError> {
    mono_proto_client::dispatch::get_pinned_messages(handle, chat_id, limit)
}

#[uniffi::export]
pub fn get_cloud_drafts(handle: u64) -> Result<Vec<crate::CloudDraft>, MtprotoError> {
    mono_proto_client::drafts::get_cloud_drafts(handle)
}

#[uniffi::export]
pub fn save_cloud_draft(handle: u64, draft: crate::CloudDraft) -> Result<(), MtprotoError> {
    mono_proto_client::drafts::save_cloud_draft(handle, draft)
}

#[uniffi::export]
pub fn get_scheduled_history(
    handle: u64,
    chat_id: i64,
) -> Result<Vec<crate::ScheduledMessageDto>, MtprotoError> {
    mono_proto_client::scheduled::get_scheduled_history(handle, chat_id)
}

#[uniffi::export]
pub fn get_scheduled_messages(
    handle: u64,
    chat_id: i64,
    ids: Vec<i32>,
) -> Result<Vec<crate::ScheduledMessageDto>, MtprotoError> {
    mono_proto_client::scheduled::get_scheduled_messages(handle, chat_id, ids)
}

#[uniffi::export]
pub fn send_scheduled_messages(
    handle: u64,
    chat_id: i64,
    ids: Vec<i32>,
) -> Result<(), MtprotoError> {
    mono_proto_client::scheduled::send_scheduled_messages(handle, chat_id, ids)
}

#[uniffi::export]
pub fn delete_scheduled_messages(
    handle: u64,
    chat_id: i64,
    ids: Vec<i32>,
) -> Result<(), MtprotoError> {
    mono_proto_client::scheduled::delete_scheduled_messages(handle, chat_id, ids)
}

#[uniffi::export]
pub fn edit_scheduled_message(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    schedule_date: i32,
    text: Option<String>,
    entities_json: Option<String>,
    no_webpage: bool,
) -> Result<(), MtprotoError> {
    mono_proto_client::scheduled::edit_scheduled_message(
        handle,
        chat_id,
        message_id,
        schedule_date,
        text,
        entities_json,
        no_webpage,
    )
}

#[uniffi::export]
pub fn import_contacts(
    handle: u64,
    contacts: Vec<crate::ContactImportSpec>,
) -> Result<crate::ContactImportResult, MtprotoError> {
    mono_proto_client::contacts::import_contacts(handle, contacts)
}

#[uniffi::export]
pub fn send_location_with_options(
    handle: u64,
    chat_id: i64,
    spec: crate::LocationSendSpec,
    reply_to_msg_id: i32,
    top_msg_id: i32,
    client_random_id: i64,
    options: crate::SendOptions,
) -> Result<crate::OutgoingMessageResult, MtprotoError> {
    mono_proto_client::dispatch::send_location_with_options(
        handle,
        chat_id,
        spec,
        reply_to_msg_id,
        top_msg_id,
        client_random_id,
        options,
    )
}

#[uniffi::export]
pub fn send_contact_with_options(
    handle: u64,
    chat_id: i64,
    spec: crate::ContactSendSpec,
    reply_to_msg_id: i32,
    top_msg_id: i32,
    client_random_id: i64,
    options: crate::SendOptions,
) -> Result<crate::OutgoingMessageResult, MtprotoError> {
    mono_proto_client::dispatch::send_contact_with_options(
        handle,
        chat_id,
        spec,
        reply_to_msg_id,
        top_msg_id,
        client_random_id,
        options,
    )
}

#[uniffi::export]
pub fn send_checklist_with_options(
    handle: u64,
    chat_id: i64,
    spec: crate::ChecklistSendSpec,
    reply_to_msg_id: i32,
    top_msg_id: i32,
    client_random_id: i64,
    options: crate::SendOptions,
) -> Result<crate::OutgoingMessageResult, MtprotoError> {
    mono_proto_client::dispatch::send_checklist_with_options(
        handle,
        chat_id,
        spec,
        reply_to_msg_id,
        top_msg_id,
        client_random_id,
        options,
    )
}

#[uniffi::export]
pub fn send_poll_with_options(
    handle: u64,
    chat_id: i64,
    spec: crate::PollSendSpec,
    reply_to_msg_id: i32,
    top_msg_id: i32,
    client_random_id: i64,
    options: crate::SendOptions,
) -> Result<crate::OutgoingMessageResult, MtprotoError> {
    mono_proto_client::dispatch::send_poll_with_options(
        handle,
        chat_id,
        spec,
        reply_to_msg_id,
        top_msg_id,
        client_random_id,
        options,
    )
}

#[uniffi::export]
pub fn send_dice_with_options(
    handle: u64,
    chat_id: i64,
    emoticon: String,
    reply_to_msg_id: i32,
    top_msg_id: i32,
    client_random_id: i64,
    options: crate::SendOptions,
) -> Result<crate::OutgoingMessageResult, MtprotoError> {
    mono_proto_client::dispatch::send_dice_with_options(
        handle,
        chat_id,
        emoticon,
        reply_to_msg_id,
        top_msg_id,
        client_random_id,
        options,
    )
}

#[uniffi::export]
pub fn send_text_message_with_options(
    handle: u64,
    chat_id: i64,
    text: String,
    reply_to_msg_id: i32,
    entities_json: Option<String>,
    top_msg_id: i32,
    webpage_url: Option<String>,
    client_random_id: i64,
    options: crate::SendOptions,
) -> Result<crate::OutgoingMessageResult, MtprotoError> {
    mono_proto_client::dispatch::send_text_message_with_options(
        handle,
        chat_id,
        text,
        reply_to_msg_id,
        entities_json,
        top_msg_id,
        webpage_url,
        client_random_id,
        options,
    )
}

#[uniffi::export]
pub fn send_text_message(
    handle: u64,
    chat_id: i64,
    text: String,
    reply_to_msg_id: i32,
    entities_json: Option<String>,
    top_msg_id: i32,
    webpage_url: Option<String>,
    client_random_id: i64,
) -> Result<MessageDto, MtprotoError> {
    mono_proto_client::dispatch::send_text_message(
        handle,
        chat_id,
        text,
        reply_to_msg_id,
        entities_json,
        top_msg_id,
        webpage_url,
        client_random_id,
    )
}

#[uniffi::export]
pub fn send_photo_message(
    handle: u64,
    chat_id: i64,
    path: String,
    caption: String,
    reply_to_msg_id: i32,
    top_msg_id: i32,
    entities_json: Option<String>,
) -> Result<MessageDto, MtprotoError> {
    mono_proto_client::dispatch::send_photo_message(
        handle,
        chat_id,
        path,
        caption,
        reply_to_msg_id,
        top_msg_id,
        entities_json,
    )
}

#[uniffi::export]
pub fn replace_uploaded_media(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    expected_key: String,
    item: UploadItemDto,
) -> Result<MessageDto, MtprotoError> {
    mono_proto_client::dispatch::replace_uploaded_media(
        handle,
        chat_id,
        message_id,
        expected_key,
        item,
    )
}

#[uniffi::export]
pub fn send_uploaded_media(
    handle: u64,
    chat_id: i64,
    item: UploadItemDto,
    reply_to_msg_id: i32,
    top_msg_id: i32,
    entities_json: Option<String>,
) -> Result<MessageDto, MtprotoError> {
    mono_proto_client::dispatch::send_uploaded_media(
        handle,
        chat_id,
        item,
        reply_to_msg_id,
        top_msg_id,
        entities_json,
    )
}

#[uniffi::export]
pub fn send_uploaded_album(
    handle: u64,
    chat_id: i64,
    items: Vec<UploadItemDto>,
    reply_to_msg_id: i32,
    top_msg_id: i32,
) -> Result<Vec<MessageDto>, MtprotoError> {
    mono_proto_client::dispatch::send_uploaded_album(
        handle,
        chat_id,
        items,
        reply_to_msg_id,
        top_msg_id,
    )
}

#[uniffi::export]
pub fn send_uploaded_media_with_options(
    handle: u64,
    chat_id: i64,
    item: UploadItemDto,
    reply_to_msg_id: i32,
    top_msg_id: i32,
    entities_json: Option<String>,
    options: crate::SendOptions,
) -> Result<crate::OutgoingMessageResult, MtprotoError> {
    mono_proto_client::dispatch::send_uploaded_media_with_options(
        handle,
        chat_id,
        item,
        reply_to_msg_id,
        top_msg_id,
        entities_json,
        options,
    )
}

#[uniffi::export]
pub fn send_uploaded_album_with_options(
    handle: u64,
    chat_id: i64,
    items: Vec<UploadItemDto>,
    reply_to_msg_id: i32,
    top_msg_id: i32,
    options: crate::SendOptions,
) -> Result<Vec<crate::OutgoingMessageResult>, MtprotoError> {
    mono_proto_client::dispatch::send_uploaded_album_with_options(
        handle,
        chat_id,
        items,
        reply_to_msg_id,
        top_msg_id,
        options,
    )
}

#[uniffi::export]
pub fn edit_text_message(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    text: String,
    entities_json: Option<String>,
) -> Result<MessageDto, MtprotoError> {
    mono_proto_client::dispatch::edit_text_message(handle, chat_id, message_id, text, entities_json)
}

#[uniffi::export]
pub fn delete_message(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    revoke: bool,
) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::delete_message(handle, chat_id, message_id, revoke)
}

#[uniffi::export]
pub fn forward_messages(
    handle: u64,
    from_chat_id: i64,
    message_ids: Vec<i32>,
    to_chat_id: i64,
    drop_author: bool,
) -> Result<Vec<MessageDto>, MtprotoError> {
    mono_proto_client::dispatch::forward_messages(
        handle,
        from_chat_id,
        message_ids,
        to_chat_id,
        drop_author,
        false,
    )
}

#[uniffi::export]
pub fn read_history(handle: u64, chat_id: i64, max_id: i32) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::read_history(handle, chat_id, max_id)
}

/// https://core.telegram.org/method/messages.readMessageContents
/// https://core.telegram.org/method/channels.readMessageContents
#[uniffi::export]
pub fn read_message_contents(
    handle: u64,
    chat_id: i64,
    message_ids: Vec<i32>,
) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::read_message_contents(handle, chat_id, message_ids)
}

/// https://core.telegram.org/method/messages.markDialogUnread
#[uniffi::export]
pub fn mark_dialog_unread(handle: u64, chat_id: i64, unread: bool) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::mark_dialog_unread(handle, chat_id, unread)
}

/// https://core.telegram.org/method/messages.getUnreadMentions
#[uniffi::export]
pub fn get_unread_mentions(
    handle: u64,
    chat_id: i64,
    offset_id: i32,
    add_offset: i32,
    limit: i32,
    top_msg_id: i32,
) -> Result<Vec<MessageDto>, MtprotoError> {
    mono_proto_client::dispatch::get_unread_mentions(
        handle, chat_id, offset_id, add_offset, limit, top_msg_id,
    )
}

/// https://core.telegram.org/method/messages.readMentions
#[uniffi::export]
pub fn read_mentions(handle: u64, chat_id: i64, top_msg_id: i32) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::read_mentions(handle, chat_id, top_msg_id)
}

/// https://core.telegram.org/method/messages.getUnreadReactions
#[uniffi::export]
pub fn get_unread_reactions(
    handle: u64,
    chat_id: i64,
    offset_id: i32,
    add_offset: i32,
    limit: i32,
    top_msg_id: i32,
) -> Result<Vec<MessageDto>, MtprotoError> {
    mono_proto_client::dispatch::get_unread_reactions(
        handle, chat_id, offset_id, add_offset, limit, top_msg_id,
    )
}

/// https://core.telegram.org/method/messages.readReactions
#[uniffi::export]
pub fn read_reactions(handle: u64, chat_id: i64, top_msg_id: i32) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::read_reactions(handle, chat_id, top_msg_id)
}

#[uniffi::export]
pub fn read_discussion(
    handle: u64,
    chat_id: i64,
    msg_id: i32,
    read_max_id: i32,
) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::read_discussion(handle, chat_id, msg_id, read_max_id)
}

#[uniffi::export]
pub fn set_typing(handle: u64, chat_id: i64, typing: bool) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::set_typing(handle, chat_id, typing)
}

#[uniffi::export]
pub fn update_status(handle: u64, offline: bool) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::update_status(handle, offline)
}

#[uniffi::export]
pub fn register_device(
    handle: u64,
    token_type: i32,
    token: String,
    secret: Vec<u8>,
    no_muted: bool,
    app_sandbox: bool,
    other_uids: Vec<i64>,
) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::register_device(
        handle,
        token_type,
        token,
        secret,
        no_muted,
        app_sandbox,
        other_uids,
    )
}

#[uniffi::export]
pub fn unregister_device(
    handle: u64,
    token_type: i32,
    token: String,
    other_uids: Vec<i64>,
) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::unregister_device(handle, token_type, token, other_uids)
}

#[uniffi::export]
pub fn get_notify_settings(
    handle: u64,
    peer_kind: String,
    chat_id: i64,
) -> Result<NotifySettingsDto, MtprotoError> {
    mono_proto_client::dispatch::get_notify_settings(handle, peer_kind, chat_id)
}

#[uniffi::export]
pub fn update_notify_settings(
    handle: u64,
    peer_kind: String,
    chat_id: i64,
    show_previews: Option<bool>,
    silent: bool,
    mute_until: i32,
    stories_muted: bool,
    sound: String,
) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::update_notify_settings(
        handle,
        peer_kind,
        chat_id,
        show_previews,
        silent,
        mute_until,
        stories_muted,
        sound,
    )
}

#[uniffi::export]
pub fn reset_notify_settings(handle: u64) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::reset_notify_settings(handle)
}

#[uniffi::export]
pub fn join_chat(handle: u64, chat_id: i64) -> Result<JoinChatDto, MtprotoError> {
    mono_proto_client::dispatch::join_chat(handle, chat_id)
}

#[uniffi::export]
pub fn unblock_user(handle: u64, chat_id: i64) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::unblock_user(handle, chat_id)
}

#[uniffi::export]
pub fn set_contact_joined_silent(handle: u64, silent: bool) -> Result<(), MtprotoError> {
    mono_proto_client::dispatch::set_contact_joined_silent(handle, silent)
}

#[uniffi::export]
pub fn get_notify_exceptions(
    handle: u64,
    compare_sound: bool,
) -> Result<Vec<NotifyExceptionDto>, MtprotoError> {
    mono_proto_client::dispatch::get_notify_exceptions(handle, compare_sound)
}

#[uniffi::export]
pub fn decrypt_push_payload(secret: Vec<u8>, payload: String) -> Result<String, MtprotoError> {
    mono_proto_messages::notifications::decrypt_push_payload(secret, payload)
}

#[uniffi::export]
pub fn get_profile(handle: u64, peer_id: i64) -> Result<ProfileDto, MtprotoError> {
    mono_proto_client::dispatch::get_profile(handle, peer_id)
}

#[uniffi::export]
pub fn get_group_admin_tags(handle: u64, chat_id: i64) -> Result<String, MtprotoError> {
    mono_proto_client::dispatch::get_group_admin_tags(handle, chat_id)
}

/// `messages.getSearchCounters` counts per filter (photo_video/document/url/gif/voice/music/...).
#[uniffi::export]
pub fn get_search_counters(
    handle: u64,
    chat_id: i64,
    filters: Vec<String>,
) -> Result<String, MtprotoError> {
    mono_proto_client::dispatch::get_search_counters(handle, chat_id, filters)
}

/// Participant page with roles for groups and channels, as compact JSON.
#[uniffi::export]
pub fn get_participants(
    handle: u64,
    chat_id: i64,
    filter: String,
    query: String,
    offset: i32,
    limit: i32,
) -> Result<String, MtprotoError> {
    mono_proto_client::dispatch::get_participants(handle, chat_id, filter, query, offset, limit)
}

/// Groups and channels shared with a user, as compact JSON.
#[uniffi::export]
pub fn get_common_chats(
    handle: u64,
    user_id: i64,
    max_id: i64,
    limit: i32,
) -> Result<String, MtprotoError> {
    mono_proto_client::dispatch::get_common_chats(handle, user_id, max_id, limit)
}

#[uniffi::export]
pub fn start_updates(handle: u64) -> Result<(), MtprotoError> {
    mono_proto_client::updates::start_updates(handle)
}

#[uniffi::export]
pub fn suspend_settled_background_updates(handle: u64) -> Option<u64> {
    mono_proto_client::updates::suspend_settled_background_updates(handle)
}

#[uniffi::export]
pub fn request_background_update_difference(handle: u64) -> bool {
    mono_proto_client::updates::request_background_update_difference(handle)
}

#[uniffi::export]
pub fn clear_active_dialog(handle: u64) -> Result<(), MtprotoError> {
    mono_proto_client::updates::clear_active_dialog(handle)
}

#[uniffi::export]
pub fn set_visible_update_dialog(handle: u64, peer: Option<i64>) {
    mono_proto_client::updates::set_visible_update_dialog(handle, peer);
}

#[uniffi::export]
pub fn drain_updates(handle: u64) -> Result<UpdateDrainDto, MtprotoError> {
    let drain = mono_proto_client::updates::drain_updates(handle)?;
    Ok(UpdateDrainDto {
        batches: drain.batches.into_iter().map(Into::into).collect(),
        live_events: drain.live_events.into_iter().map(Into::into).collect(),
        replay_required: drain.replay_required,
    })
}

#[uniffi::export]
pub fn pending_update_batches(handle: u64) -> Result<Vec<UpdateBatchDto>, MtprotoError> {
    Ok(mono_proto_client::updates::pending_update_batches(handle)?
        .into_iter()
        .map(Into::into)
        .collect())
}

#[uniffi::export]
pub fn acknowledge_update_batch(
    handle: u64,
    account_generation: i64,
    batch_id: i64,
) -> Result<(), MtprotoError> {
    mono_proto_client::updates::acknowledge_update_batch(handle, account_generation, batch_id)
}

#[uniffi::export]
pub fn animated_emoji_max(handle: u64) -> Result<i32, MtprotoError> {
    mono_proto_client::extras::animated_emoji_max(handle)
}

#[uniffi::export]
pub fn custom_emoji_is_free(handle: u64, document_id: i64) -> Result<bool, MtprotoError> {
    mono_proto_client::extras::custom_emoji_is_free(handle, document_id)
}

#[uniffi::export]
pub fn get_updates_state(handle: u64) -> Result<UpdatesStateDto, MtprotoError> {
    mono_proto_client::updates::get_updates_state(handle)
}

#[uniffi::export]
pub fn download_message_media(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    dest_path: String,
) -> Result<String, MtprotoError> {
    mono_proto_client::media_download::download_message_media(
        handle,
        chat_id,
        message_id,
        dest_path,
        proto_media::location::MediaDownloadKind::Full,
    )
}

#[uniffi::export]
pub fn download_message_media_checked(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    dest_path: String,
    expected_cache_key: String,
    kind: String,
    offset: Option<i64>,
) -> Result<String, MtprotoError> {
    let kind = match kind.as_str() {
        "thumb" => proto_media::location::MediaDownloadKind::Thumb,
        "display" => proto_media::location::MediaDownloadKind::Display,
        "full" => proto_media::location::MediaDownloadKind::Full,
        _ => return Err(MtprotoError::Message("invalid media download kind".into())),
    };
    mono_proto_client::media_download::download_message_media_range_checked(
        handle,
        chat_id,
        message_id,
        dest_path,
        kind,
        offset,
        Some(&expected_cache_key),
    )
}

#[uniffi::export]
pub fn download_message_media_chunk(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    dest_path: String,
    offset: i64,
) -> Result<String, MtprotoError> {
    mono_proto_client::media_download::download_message_media_range(
        handle,
        chat_id,
        message_id,
        dest_path,
        proto_media::location::MediaDownloadKind::Full,
        Some(offset),
    )
}

#[uniffi::export]
pub fn download_message_thumb(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    dest_path: String,
) -> Result<String, MtprotoError> {
    mono_proto_client::media_download::download_message_media(
        handle,
        chat_id,
        message_id,
        dest_path,
        proto_media::location::MediaDownloadKind::Thumb,
    )
}

#[uniffi::export]
pub fn peek_message_inline_thumb(handle: u64, chat_id: i64, message_id: i32) -> Option<Vec<u8>> {
    mono_proto_client::media_download::peek_message_inline_thumb(handle, chat_id, message_id)
}

#[uniffi::export]
pub fn peek_peer_inline_thumb(handle: u64, peer_id: i64) -> Option<Vec<u8>> {
    mono_proto_client::media_download::peek_peer_inline_thumb(handle, peer_id)
}

#[uniffi::export]
pub fn download_message_display(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    dest_path: String,
) -> Result<String, MtprotoError> {
    mono_proto_client::media_download::download_message_media(
        handle,
        chat_id,
        message_id,
        dest_path,
        proto_media::location::MediaDownloadKind::Display,
    )
}

#[uniffi::export]
pub fn download_custom_emoji(
    handle: u64,
    document_id: i64,
    dest_path: String,
) -> Result<String, MtprotoError> {
    mono_proto_client::media_download::download_custom_emoji(handle, document_id, dest_path)
}

#[uniffi::export]
pub fn get_sticker_pack(handle: u64, document_id: i64) -> Result<StickerPackDto, MtprotoError> {
    mono_proto_client::extras::get_sticker_pack(handle, document_id)
}

#[uniffi::export]
pub fn get_sticker_set(
    handle: u64,
    set_id: i64,
    access_hash: i64,
) -> Result<StickerPackDto, MtprotoError> {
    mono_proto_client::extras::get_sticker_set(handle, set_id, access_hash)
}

#[uniffi::export]
pub fn get_all_stickers(handle: u64, hash: i64) -> Result<StickerCatalogDto, MtprotoError> {
    mono_proto_client::extras::get_all_stickers(handle, hash)
}

#[uniffi::export]
pub fn get_emoji_stickers(handle: u64, hash: i64) -> Result<StickerCatalogDto, MtprotoError> {
    mono_proto_client::extras::get_emoji_stickers(handle, hash)
}

#[uniffi::export]
pub fn get_stickers(
    handle: u64,
    emoticon: String,
    hash: i64,
) -> Result<StickerListDto, MtprotoError> {
    mono_proto_client::extras::get_stickers(handle, emoticon, hash)
}

#[uniffi::export]
pub fn resolve_username(handle: u64, username: String) -> Result<ResolvedPeerDto, MtprotoError> {
    mono_proto_client::extras::resolve_username(handle, username)
}

#[uniffi::export]
pub fn get_inline_bot_results(
    handle: u64,
    chat_id: i64,
    bot_id: i64,
    query: String,
    offset: String,
) -> Result<InlineBotResultsDto, MtprotoError> {
    mono_proto_client::extras::get_inline_bot_results(handle, chat_id, bot_id, query, offset)
}

#[uniffi::export]
pub fn send_inline_bot_result(
    handle: u64,
    chat_id: i64,
    query_id: i64,
    result_id: String,
    reply_to_msg_id: i32,
    top_msg_id: i32,
) -> Result<MessageDto, MtprotoError> {
    mono_proto_client::extras::send_inline_bot_result(
        handle,
        chat_id,
        query_id,
        result_id,
        reply_to_msg_id,
        top_msg_id,
    )
}

#[uniffi::export]
pub fn get_saved_gifs(handle: u64) -> Result<Vec<SavedGifDto>, MtprotoError> {
    mono_proto_client::extras::get_saved_gifs(handle)
}

#[uniffi::export]
pub fn edit_live_location(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    latitude: Option<f64>,
    longitude: Option<f64>,
    heading: Option<i32>,
    stopped: bool,
) -> Result<(), MtprotoError> {
    mono_proto_client::extras::edit_live_location(
        handle, chat_id, message_id, latitude, longitude, heading, stopped,
    )
}

#[uniffi::export]
pub fn send_location(
    handle: u64,
    chat_id: i64,
    latitude: f64,
    longitude: f64,
    live_period: i32,
    heading: i32,
    reply_to_msg_id: i32,
) -> Result<(), MtprotoError> {
    mono_proto_client::extras::send_location(
        handle,
        chat_id,
        latitude,
        longitude,
        live_period,
        heading,
        reply_to_msg_id,
    )
}

#[uniffi::export]
pub fn get_message_reactions_page(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    offset: Option<String>,
) -> Result<ReactionPeersDto, MtprotoError> {
    mono_proto_client::extras::get_message_reactions_page(handle, chat_id, message_id, offset)
}

#[uniffi::export]
pub fn get_poll_votes_page(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    offset: Option<String>,
) -> Result<PollVotersDto, MtprotoError> {
    mono_proto_client::extras::get_poll_votes_page(handle, chat_id, message_id, offset)
}

#[uniffi::export]
pub fn get_message_reactions_list(
    handle: u64,
    chat_id: i64,
    message_id: i32,
) -> Result<ReactionPeersDto, MtprotoError> {
    mono_proto_client::extras::get_message_reactions_list(handle, chat_id, message_id)
}

#[uniffi::export]
pub fn get_poll_votes(
    handle: u64,
    chat_id: i64,
    message_id: i32,
) -> Result<PollVotersDto, MtprotoError> {
    mono_proto_client::extras::get_poll_votes(handle, chat_id, message_id)
}

#[uniffi::export]
pub fn remove_checklist_item(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    edit: crate::ChecklistTextEditDto,
) -> Result<(), MtprotoError> {
    mono_proto_client::checklists::remove_checklist_item(handle, chat_id, message_id, edit)
}

#[uniffi::export]
pub fn edit_checklist_text(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    edit: crate::ChecklistTextEditDto,
) -> Result<(), MtprotoError> {
    mono_proto_client::checklists::edit_checklist_text(handle, chat_id, message_id, edit)
}

#[uniffi::export]
pub fn edit_checklist_title(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    title: String,
) -> Result<(), MtprotoError> {
    mono_proto_client::checklists::edit_checklist_title(handle, chat_id, message_id, title)
}

#[uniffi::export]
pub fn close_poll(handle: u64, chat_id: i64, message_id: i32) -> Result<(), MtprotoError> {
    mono_proto_client::polls::close_poll(handle, chat_id, message_id)
}

#[uniffi::export]
pub fn send_poll_vote(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    options: Vec<Vec<u8>>,
) -> Result<(), MtprotoError> {
    mono_proto_client::extras::send_poll_vote(handle, chat_id, message_id, options)
}

#[uniffi::export]
pub fn append_todo_items(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    first_id: i32,
    titles: Vec<String>,
) -> Result<(), MtprotoError> {
    mono_proto_client::extras::append_todo_items(handle, chat_id, message_id, first_id, titles)
}

#[uniffi::export]
pub fn toggle_todo_completed(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    completed: Vec<i32>,
    incompleted: Vec<i32>,
) -> Result<(), MtprotoError> {
    mono_proto_client::extras::toggle_todo_completed(
        handle,
        chat_id,
        message_id,
        completed,
        incompleted,
    )
}

#[uniffi::export]
pub fn get_bot_callback_answer(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    data_hex: String,
) -> Result<BotCallbackAnswerDto, MtprotoError> {
    mono_proto_client::extras::get_bot_callback_answer(handle, chat_id, message_id, data_hex)
}

#[uniffi::export]
pub fn send_saved_gif(
    handle: u64,
    chat_id: i64,
    document_id: i64,
    reply_to_msg_id: i32,
    top_msg_id: i32,
) -> Result<MessageDto, MtprotoError> {
    mono_proto_client::extras::send_saved_gif(
        handle,
        chat_id,
        document_id,
        reply_to_msg_id,
        top_msg_id,
    )
}

#[uniffi::export]
pub fn send_sticker(
    handle: u64,
    chat_id: i64,
    set_id: i64,
    access_hash: i64,
    document_id: i64,
    reply_to_msg_id: i32,
    top_msg_id: i32,
    random_id: i64,
) -> Result<MessageDto, MtprotoError> {
    mono_proto_client::extras::send_sticker_with_random_id(
        handle,
        chat_id,
        (set_id, access_hash),
        document_id,
        reply_to_msg_id,
        top_msg_id,
        random_id,
    )
}

#[uniffi::export]
pub fn send_reaction(
    handle: u64,
    chat_id: i64,
    message_id: i32,
    emoticon: String,
    document_id: i64,
) -> Result<(), MtprotoError> {
    mono_proto_client::extras::send_reaction(handle, chat_id, message_id, emoticon, document_id)
}

#[uniffi::export]
pub fn get_discussion_message(
    handle: u64,
    chat_id: i64,
    message_id: i32,
) -> Result<DiscussionDto, MtprotoError> {
    mono_proto_client::extras::get_discussion_message(handle, chat_id, message_id)
}

#[uniffi::export]
pub fn get_recent_reactions(handle: u64) -> Result<Vec<ReactionChoiceDto>, MtprotoError> {
    mono_proto_client::extras::get_recent_reactions(handle)
}

#[uniffi::export]
pub fn create_lottie(data: Vec<u8>) -> Result<u64, MtprotoError> {
    lottie::create_lottie(data)
}

#[uniffi::export]
pub fn destroy_lottie(handle: u64) {
    lottie::destroy_lottie(handle)
}

#[uniffi::export]
pub fn lottie_frame_count(handle: u64) -> Result<u32, MtprotoError> {
    lottie::lottie_frame_count(handle)
}

#[uniffi::export]
pub fn lottie_frame_rate(handle: u64) -> Result<f32, MtprotoError> {
    lottie::lottie_frame_rate(handle)
}

#[uniffi::export]
pub fn lottie_size(handle: u64) -> Result<LottieSize, MtprotoError> {
    let (width, height) = lottie::lottie_size(handle)?;
    Ok(LottieSize { width, height })
}

#[uniffi::export]
pub fn render_lottie_frame(
    handle: u64,
    frame: f32,
    width: u32,
    height: u32,
) -> Result<Vec<u8>, MtprotoError> {
    lottie::render_lottie_frame(handle, frame, width, height)
}

#[uniffi::export]
pub fn create_vpx_decoder() -> Result<u64, MtprotoError> {
    vpx::create_vpx_decoder()
}

#[uniffi::export]
pub fn destroy_vpx_decoder(handle: u64) {
    vpx::destroy_vpx_decoder(handle)
}

#[uniffi::export]
pub fn decode_vpx_packet(handle: u64, data: Vec<u8>) -> Result<Option<VpxFrame>, MtprotoError> {
    vpx::decode_vpx_packet(handle, data)
}

#[uniffi::export]
pub fn decode_vpx_packet_sized(
    handle: u64,
    data: Vec<u8>,
    max_side: u32,
) -> Result<Option<VpxFrame>, MtprotoError> {
    vpx::decode_vpx_packet_sized(handle, data, max_side)
}

#[uniffi::export]
pub fn decode_vpx_alpha_packet_sized(
    handle: u64,
    data: Vec<u8>,
    max_side: u32,
) -> Result<Option<VpxAlphaFrame>, MtprotoError> {
    vpx::decode_vpx_alpha_packet_sized(handle, data, max_side)
}

#[uniffi::export]
pub fn get_message_read_participants(
    handle: u64,
    chat_id: i64,
    msg_id: i32,
) -> Result<ReadParticipantsDto, MtprotoError> {
    mono_proto_client::extras::get_message_read_participants(handle, chat_id, msg_id)
}

#[uniffi::export]
pub fn get_outbox_read_date(
    handle: u64,
    chat_id: i64,
    msg_id: i32,
) -> Result<OutboxReadDto, MtprotoError> {
    mono_proto_client::extras::get_outbox_read_date(handle, chat_id, msg_id)
}

#[uniffi::export]
pub fn get_read_receipt_config(handle: u64) -> Result<ReadReceiptConfigDto, MtprotoError> {
    mono_proto_client::extras::get_read_receipt_config(handle)
}

#[uniffi::export]
pub fn decode_vpx_alpha_packet(
    handle: u64,
    data: Vec<u8>,
) -> Result<Option<VpxAlphaFrame>, MtprotoError> {
    vpx::decode_vpx_alpha_packet(handle, data)
}

#[uniffi::export]
pub fn create_waveform(duration_us: u64) -> Result<u64, MtprotoError> {
    waveform::create(duration_us)
}

#[uniffi::export]
pub fn add_waveform_pcm(
    handle: u64,
    samples: Vec<i16>,
    sample_rate: u32,
    channels: u32,
    presentation_time_us: u64,
) -> Result<(), MtprotoError> {
    waveform::add_pcm(handle, samples, sample_rate, channels, presentation_time_us)
}

#[uniffi::export]
pub fn finish_waveform(handle: u64) -> Result<Vec<f32>, MtprotoError> {
    waveform::finish(handle)
}

#[uniffi::export]
pub fn destroy_waveform(handle: u64) {
    waveform::destroy(handle)
}

#[uniffi::export]
pub fn generate_qr_code(text: String, size: u32) -> Result<crate::QrCodeMatrix, MtprotoError> {
    qr::generate(&text, size)
}

#[uniffi::export]
pub fn decode_qr_code(
    luma: Vec<u8>,
    width: u32,
    height: u32,
) -> Result<Option<String>, MtprotoError> {
    qr::decode(luma, width, height)
}
