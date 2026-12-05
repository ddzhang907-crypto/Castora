#include "../src/localization.h"
#include <iostream>

using namespace xcast::linux_sender;
int main(int argc, char **argv) {
    QCoreApplication app(argc, argv);
    if (argc != 3) return 1;
    if (!isChineseUi("zh-CN") || !isChineseUi("zh-TW") || isChineseUi("en-US") || isChineseUi("de-DE")) return 2;
    const std::string original = "正在投屏，系统声音已开启";
    for (int i = 1; i < argc; ++i) {
        QTranslator translator;
        if (!translator.load(QString::fromLocal8Bit(argv[i]))) return 3;
        app.installTranslator(&translator);
        const bool chinese = QString::fromLocal8Bit(argv[i]).contains("_zh");
        if (QCoreApplication::translate("XCast", "Start casting") != (chinese ? QString::fromUtf8("开始投屏") : QStringLiteral("Start casting"))) return 4;
        if (displayMessage(original) != (chinese ? QString::fromStdString(original) : QStringLiteral("Casting with system audio"))) return 5;
        if (original != "正在投屏，系统声音已开启") return 6;
        if (displayMessage("系统已休眠，请重新开始投屏。").contains("系统") != chinese) return 7;
        if (!displayMessage("").isEmpty()) return 8;
        app.removeTranslator(&translator);
    }
    std::cout << "PASS Qt catalogs, fallback selection, diagnostic translation and unchanged wire messages\n";
    return 0;
}
