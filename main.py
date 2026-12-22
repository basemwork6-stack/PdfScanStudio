"""BSM Scanner — برنامج PDF الشامل. Entry point."""
import os
import sys


def main():
    if sys.platform == "win32":
        try:
            import ctypes
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("BSMScanner.App")
        except Exception:
            pass
    from PySide6.QtCore import Qt
    from PySide6.QtGui import QIcon
    from PySide6.QtWidgets import QApplication, QSplashScreen
    from PySide6.QtGui import QPixmap

    # the Word/Excel/PowerPoint editor is shown by Windows' web view, whose cache must be in a writable folder
    os.environ.setdefault("WEBVIEW2_USER_DATA_FOLDER",
                          os.path.join(os.environ.get("LOCALAPPDATA") or os.path.expanduser("~"), "BSMScanner", "webview"))
    try:
        from PySide6.QtWebView import QtWebView
        QtWebView.initialize()   # must come before the application object
    except Exception:
        pass   # the editor then opens in the browser

    app = QApplication(sys.argv)
    app.setOrganizationName("BSMScanner")
    app.setApplicationName("BSMScanner")

    from app.core import i18n, settings
    from app.core.paths import resource
    try:
        settings.migrate_from_old()
    except Exception:
        pass
    # "--lang en" (used by the installer's first launch) overrides the saved language
    if "--lang" in sys.argv:
        i = sys.argv.index("--lang")
        if i + 1 < len(sys.argv):
            settings.set("language", sys.argv[i + 1])
    i18n.set_language(settings.get("language"))
    app.setLayoutDirection(Qt.RightToLeft if i18n.is_rtl() else Qt.LeftToRight)

    icon = resource("assets", "icon.ico")
    if os.path.isfile(icon):
        app.setWindowIcon(QIcon(icon))
    splash = None
    logo = resource("assets", "splash.png")
    if os.path.isfile(logo):
        splash = QSplashScreen(QPixmap(logo))
        splash.show()
        app.processEvents()

    # fonts shipped with the app (Cairo, Tajawal, IBM Plex Sans Arabic) become available everywhere
    from PySide6.QtGui import QFontDatabase
    from app.core.fonts import bundled_font_files
    for f in bundled_font_files():
        QFontDatabase.addApplicationFont(f)
    from app.gui import theme
    theme.apply(app, settings.get("theme"), settings.get("ui_scale"), settings.get("ui_font"))
    from app.gui.main_window import MainWindow

    # a file passed on the command line (double-click / "Open with") opens directly in the editor
    path = next((a for a in sys.argv[1:] if os.path.isfile(a)), None)
    win = MainWindow(path)
    win.show()
    if splash:
        splash.finish(win)
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
