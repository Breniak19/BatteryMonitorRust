use serde::{Deserialize, Serialize};
use tauri::{Manager, State};

#[derive(Deserialize, Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
struct ServiceConfig {
    enabled: bool,
    interval_ms: u32,
    unit: String,
    invert: bool,
    pause_on_screen_off: bool,
}

#[derive(Clone)]
struct AppState {
    #[cfg(target_os = "android")]
    native: native::NativeBridge<tauri::Wry>,
}

#[cfg(target_os = "android")]
mod native {
    use serde::de::DeserializeOwned;
    use tauri::plugin::{Builder, PluginHandle, TauriPlugin};
    use tauri::{Manager, Runtime};

    pub struct NativeBridge<R: Runtime>(PluginHandle<R>);

    impl<R: Runtime> Clone for NativeBridge<R> {
        fn clone(&self) -> Self {
            Self(self.0.clone())
        }
    }

    impl<R: Runtime> NativeBridge<R> {
        pub async fn call<T: DeserializeOwned>(
            &self,
            command: &str,
            payload: serde_json::Value,
        ) -> Result<T, String> {
            self.0
                .run_mobile_plugin_async(command, payload)
                .await
                .map_err(|e| format!("Error del plugin nativo Android: {e}"))
        }
    }

    pub fn init<R: Runtime>() -> TauriPlugin<R> {
        Builder::new("voltio-native")
            .setup(|app, api| {
                let handle = api.register_android_plugin("com.breniak19.voltio", "BatteryPlugin")?;
                app.manage(NativeBridge(handle));
                Ok(())
            })
            .build()
    }
}

#[cfg(not(target_os = "android"))]
mod native {
    use tauri::plugin::{Builder, TauriPlugin};
    use tauri::Runtime;

    #[derive(Clone)]
    pub struct NativeBridge;

    pub fn init<R: Runtime>() -> TauriPlugin<R> {
        Builder::new("voltio-native").build()
    }
}

#[tauri::command]
async fn get_battery_snapshot(
    state: State<'_, AppState>,
    invert: Option<bool>,
) -> Result<serde_json::Value, String> {
    let invert = invert.unwrap_or(false);
    #[cfg(target_os = "android")]
    {
        state
            .native
            .call("getBatterySnapshot", serde_json::json!({ "invert": invert }))
            .await
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (state, invert);
        Err("El monitor de batería solo está disponible en Android.".to_string())
    }
}

#[tauri::command]
async fn notification_permission_status(state: State<'_, AppState>) -> Result<serde_json::Value, String> {
    #[cfg(target_os = "android")]
    {
        state
            .native
            .call("notificationPermissionStatus", serde_json::json!({}))
            .await
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = state;
        Ok(serde_json::json!({ "granted": false }))
    }
}

#[tauri::command]
async fn request_notification_permission(
    state: State<'_, AppState>,
) -> Result<serde_json::Value, String> {
    #[cfg(target_os = "android")]
    {
        state
            .native
            .call("ensureNotificationPermission", serde_json::json!({}))
            .await
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = state;
        Ok(serde_json::json!({ "granted": false }))
    }
}

#[tauri::command]
async fn set_battery_service(
    state: State<'_, AppState>,
    config: ServiceConfig,
) -> Result<serde_json::Value, String> {
    let payload = serde_json::to_value(&config)
        .map_err(|e| format!("Configuración inválida: {e}"))?;
    #[cfg(target_os = "android")]
    {
        state.native.call("configureService", payload).await
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (state, payload);
        Ok(serde_json::json!({ "active": false, "granted": false }))
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(native::init())
        .setup(|app| {
            #[cfg(target_os = "android")]
            {
                let native = app
                    .state::<native::NativeBridge<tauri::Wry>>()
                    .inner()
                    .clone();
                app.manage(AppState { native });
            }
            #[cfg(not(target_os = "android"))]
            {
                app.manage(AppState {});
            }
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_battery_snapshot,
            notification_permission_status,
            request_notification_permission,
            set_battery_service
        ])
        .run(tauri::generate_context!())
        .expect("error al iniciar Voltio");
}
