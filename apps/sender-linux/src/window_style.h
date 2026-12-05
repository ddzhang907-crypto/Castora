#pragma once
#include <QCoreApplication>
#include <QComboBox>
#include <QIcon>
#include <QPainter>
#include <QPainterPath>
#include <QPixmap>
#include <QProxyStyle>
#include <QStyle>
#include <QStyledItemDelegate>
#include <QWidget>

namespace xcast::linux_sender::ui {
// Match the Windows sender palette; widgets remain native Qt controls.
inline const QColor background("#f5f6f8"), surface("#ffffff"), text("#1d222d"),
    secondary("#565e70"), accent("#344d81"), success("#237845"), error("#b4232d"), border("#cfd8e4");
enum class Glyph { Cast, Display, Refresh, Check };
inline void glyph(QPainter &p, const QRectF &r, Glyph kind, const QColor &color) {
    p.save();
    p.translate(r.topLeft()); p.scale(r.width() / 24, r.height() / 24);
    p.setRenderHint(QPainter::Antialiasing);
    p.setPen(QPen(color, 1.7, Qt::SolidLine, Qt::RoundCap, Qt::RoundJoin)); p.setBrush(Qt::NoBrush);
    switch (kind) {
    case Glyph::Cast: {
        QPainterPath path; path.moveTo(3, 8); path.lineTo(3, 4); path.lineTo(21, 4);
        path.lineTo(21, 18); path.lineTo(15, 18); p.drawPath(path);
        p.drawArc(QRectF(-5, 12, 16, 16), 0, 90 * 16);
        p.drawArc(QRectF(-1, 16, 8, 8), 0, 90 * 16);
        p.setPen(Qt::NoPen); p.setBrush(color); p.drawEllipse(QPointF(3, 20), 1.1, 1.1);
        break;
    }
    case Glyph::Display:
        p.drawRoundedRect(QRectF(2, 3, 20, 14), 2, 2);
        p.drawLine(QPointF(12, 17), QPointF(12, 21));
        p.drawLine(QPointF(7, 21), QPointF(17, 21)); break;
    case Glyph::Refresh:
        p.drawArc(QRectF(4, 4, 16, 16), 35 * 16, 290 * 16);
        p.drawLine(QPointF(20, 3), QPointF(20, 8));
        p.drawLine(QPointF(20, 8), QPointF(15, 8)); break;
    case Glyph::Check:
        p.drawLine(QPointF(6, 12), QPointF(10, 16));
        p.drawLine(QPointF(10, 16), QPointF(18, 8)); break;
    }
    p.restore();
}
inline QIcon icon(Glyph kind, const QColor &color = accent) {
    QIcon result;
    for (int size : {20, 24, 36, 40}) for (int scale : {1, 2, 3}) {
        QPixmap pixmap(size * scale, size * scale); pixmap.setDevicePixelRatio(scale);
        pixmap.fill(Qt::transparent); QPainter p(&pixmap);
        glyph(p, QRectF(0, 0, size, size), kind, color); p.end(); result.addPixmap(pixmap);
    }
    return result;
}
class Symbol final : public QWidget {
    Glyph kind_;
    QColor color_;
  public:
    Symbol(Glyph kind, const QColor &color, int size) : kind_(kind), color_(color) { setFixedSize(size, size); }
  protected:
    void paintEvent(QPaintEvent *) override { QPainter p(this); glyph(p, rect(), kind_, color_); }
};
class Style final : public QProxyStyle {
  public:
    Style() : QProxyStyle("Fusion") {}
    void drawPrimitive(PrimitiveElement element, const QStyleOption *option, QPainter *p,
                       const QWidget *widget = nullptr) const override {
        if (element != PE_IndicatorCheckBox && element != PE_IndicatorArrowDown) {
            QProxyStyle::drawPrimitive(element, option, p, widget); return;
        }
        p->save(); p->setRenderHint(QPainter::Antialiasing);
        const bool enabled = option->state & State_Enabled;
        if (element == PE_IndicatorArrowDown) {
            const auto center = QRectF(option->rect).center();
            p->setPen(QPen(enabled ? secondary : QColor("#565e70"), 1.6, Qt::SolidLine, Qt::RoundCap));
            p->drawLine(center + QPointF(-4, -2), center + QPointF(0, 2));
            p->drawLine(center + QPointF(0, 2), center + QPointF(4, -2));
        } else {
            const bool checked = option->state & State_On;
            p->setPen(QPen(enabled && checked ? accent : QColor("#565e70"), 1.2));
            p->setBrush(checked ? enabled ? accent : QColor("#565e70") : QColor("#f5f6f8"));
            const auto box = QRectF(option->rect).adjusted(1, 1, -1, -1);
            p->drawRoundedRect(box, 4, 4);
            if (checked) glyph(*p, box.adjusted(-1, -1, 1, 1), Glyph::Check, background);
        }
        p->restore();
    }
};
class ScreenPicker final : public QComboBox {
  protected:
    void paintEvent(QPaintEvent *event) override {
        QComboBox::paintEvent(event);
        QPainter p(this); p.setRenderHint(QPainter::Antialiasing);
        p.setPen(QPen(isEnabled() ? secondary : QColor("#565e70"), 1.6, Qt::SolidLine, Qt::RoundCap));
        const QPointF center(width() - 18, height() / 2.0);
        p.drawLine(center + QPointF(-4, -2), center + QPointF(0, 2));
        p.drawLine(center + QPointF(0, 2), center + QPointF(4, -2));
    }
};
class ScreenIllustration final : public QWidget {
  public:
    explicit ScreenIllustration(QWidget *parent = nullptr) : QWidget(parent) {
        setMinimumHeight(134); setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Preferred);
        setAccessibleName(QCoreApplication::translate("XCast", "Screen mirroring illustration"));
    }
  protected:
    void paintEvent(QPaintEvent *) override {
        QPainter p(this); p.setRenderHint(QPainter::Antialiasing);
        const QRectF screen((width() - 182) / 2.0, (height() - 126) / 2.0, 182, 110);
        QLinearGradient fill(screen.topLeft(), screen.bottomRight());
        fill.setColorAt(0, QColor("#243c51")); fill.setColorAt(1, QColor("#18212d"));
        p.setPen(QPen(QColor("#58758d"), 1.5)); p.setBrush(fill); p.drawRoundedRect(screen, 10, 10);
        glyph(p, QRectF(screen.center().x() - 20, screen.center().y() - 20, 40, 40), Glyph::Cast, accent);
        p.setPen(QPen(QColor("#58758d"), 2, Qt::SolidLine, Qt::RoundCap));
        p.drawLine(QPointF(screen.center().x(), screen.bottom()), QPointF(screen.center().x(), screen.bottom() + 12));
        p.drawLine(QPointF(screen.center().x() - 28, screen.bottom() + 13), QPointF(screen.center().x() + 28, screen.bottom() + 13));
    }
};
class DeviceDelegate final : public QStyledItemDelegate {
  public:
    using QStyledItemDelegate::QStyledItemDelegate;
    QSize sizeHint(const QStyleOptionViewItem &, const QModelIndex &) const override { return {220, 84}; }
    void paint(QPainter *p, const QStyleOptionViewItem &option, const QModelIndex &index) const override {
        p->save(); p->setRenderHint(QPainter::Antialiasing);
        const bool selected = option.state & QStyle::State_Selected;
        const bool enabled = option.state & QStyle::State_Enabled;
        const QRectF card = QRectF(option.rect).adjusted(2, 3, -2, -3);
        p->setPen(QPen(selected ? accent : border, selected ? 1.5 : 1));
        p->setBrush(selected ? QColor("#e7effa") : option.state & QStyle::State_MouseOver ? QColor("#f5f6f8") : QColor("#ffffff"));
        p->drawRoundedRect(card, 12, 12);
        const QRectF box(card.left() + 14, card.center().y() - 21, 42, 42);
        p->setPen(Qt::NoPen); p->setBrush(selected ? QColor("#d7e5f6") : QColor("#f5f6f8"));
        p->drawRoundedRect(box, 10, 10);
        glyph(*p, box.adjusted(10, 10, -10, -10), Glyph::Display, selected ? accent : secondary);
        QFont font = option.font; font.setPixelSize(15); font.setWeight(QFont::DemiBold); p->setFont(font);
        p->setPen(enabled ? text : secondary);
        const int x = int(box.right() + 14), room = qMax(0, int(card.right()) - x - 42);
        p->drawText(QRect(x, int(card.top()) + 15, room, 24), Qt::AlignVCenter,
                    QFontMetrics(font).elidedText(index.data().toString(), Qt::ElideRight, room));
        font.setPixelSize(12); font.setWeight(QFont::Normal); p->setFont(font); p->setPen(secondary);
        p->drawText(QRect(x, int(card.top()) + 42, room, 20), Qt::AlignVCenter,
                    QFontMetrics(font).elidedText(index.data(Qt::UserRole + 1).toString(), Qt::ElideRight, room));
        if (selected) glyph(*p, QRectF(card.right() - 34, card.center().y() - 12, 24, 24), Glyph::Check, accent);
        if (option.state & QStyle::State_HasFocus) {
            p->setPen(QPen(accent, 1, Qt::DashLine)); p->setBrush(Qt::NoBrush);
            p->drawRoundedRect(card.adjusted(4, 4, -4, -4), 9, 9);
        }
        p->restore();
    }
};
inline const char *styleSheet = R"(
QWidget { color: #1d222d; font-size: 14px; }
QWidget#window { background: #f5f6f8; }
QLabel { background: transparent; }
QLabel#brand { font-size: 29px; font-weight: 600; }
QLabel#subtitle, QLabel#hint { color: #565e70; font-size: 12px; }
QLabel#sectionTitle { font-size: 16px; font-weight: 600; }
QLabel#mode { background: #e7effa; color: #344d81; border-radius: 14px; padding: 7px 16px; font-size: 12px; }
QLabel#count { color: #565e70; font-size: 12px; }
QFrame#card { background: #ffffff; border: 1px solid #e1e8f1; border-radius: 16px; }
QFrame#statusBar { background: #ffffff; border: 1px solid #e1e8f1; border-radius: 12px; }
QLabel#statusTitle { font-weight: 600; }
QLabel#statusText { color: #565e70; font-size: 12px; }
QComboBox { background: #f5f6f8; border: 1px solid #a0afbf; border-radius: 8px; padding: 10px 12px; min-height: 20px; }
QComboBox:hover { border-color: #565e70; }
QComboBox:focus { border: 1px solid #344d81; }
QComboBox:disabled { color: #565e70; border-color: #c1cddd; }
QComboBox::drop-down { border: none; width: 28px; }
QComboBox::down-arrow { image: none; }
QComboBox QAbstractItemView { background: #ffffff; color: #1d222d; selection-background-color: #e7effa; border: 1px solid #a0afbf; padding: 4px; }
QListWidget { background: transparent; border: none; outline: none; }
QScrollArea, QScrollArea > QWidget > QWidget { background: transparent; border: none; }
QPushButton { background: #344d81; color: #ffffff; border: 1px solid #344d81; border-radius: 21px; padding: 12px 24px; font-size: 15px; font-weight: 600; }
QPushButton:hover { background: #2c507e; border-color: #2c507e; }
QPushButton:pressed { background: #234269; }
QPushButton:focus { border: 2px solid #1d222d; }
QPushButton:disabled { background: #e1e8f1; border-color: #e1e8f1; color: #565e70; }
QPushButton[active="true"] { background: #e7effa; color: #344d81; border: 1px solid #a0afbf; }
QPushButton[active="true"]:hover { background: #d7e5f6; }
QPushButton[active="true"]:disabled { background: #e1e8f1; border-color: #a0afbf; color: #565e70; }
QToolButton { background: transparent; color: #565e70; border: 1px solid transparent; border-radius: 7px; padding: 6px 8px; }
QToolButton:hover { color: #1d222d; background: #e1e8f1; }
QToolButton:focus { border-color: #344d81; }
QToolButton:disabled { color: #565e70; }
QCheckBox { spacing: 10px; min-height: 28px; }
QCheckBox:disabled { color: #565e70; }
QCheckBox::indicator { width: 18px; height: 18px; }
QPlainTextEdit { background: #ffffff; color: #565e70; border: 1px solid #cfd8e4; border-radius: 21px; padding: 10px; font-size: 12px; }
QScrollBar:vertical { background: transparent; width: 8px; margin: 2px; }
QScrollBar::handle:vertical { background: #a0afbf; border-radius: 3px; min-height: 24px; }
QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical { height: 0; }
QScrollBar::add-page:vertical, QScrollBar::sub-page:vertical { background: transparent; }
QMenu { background: #ffffff; color: #1d222d; border: 1px solid #cfd8e4; padding: 6px; }
QMenu::item { padding: 8px 20px; }
QMenu::item:selected { background: #e7effa; }
QToolTip { background: #ffffff; color: #1d222d; border: 1px solid #a0afbf; padding: 6px; }
)";
} // namespace xcast::linux_sender::ui
