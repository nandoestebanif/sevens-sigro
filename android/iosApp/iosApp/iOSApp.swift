import SwiftUI
import ComposeApp

@main
struct iOSApp: App {
    init() {
        // Koin arranca una vez, antes de la primera pantalla (igual que SigroApp en Android).
        Modulos_iosKt.iniciarKoin()
        // envío en segundo plano de lo registrado sin señal (debe registrarse antes de terminar de abrir)
        Sincronizacion_iosKt.registrarTareaDeFondo()
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}
