package com.dodhi.util

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import androidx.core.content.res.ResourcesCompat
import com.dodhi.R
import com.dodhi.data.model.Customer
import com.dodhi.data.model.DeliveryRecord
import com.dodhi.data.model.Payment
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class PdfManager(context: Context) {
    private val appContext = context.applicationContext

    /** Bundled Nastaliq face; Roboto (Typeface.DEFAULT) has no Arabic-script glyphs. */
    private val urduTypeface: Typeface? by lazy {
        runCatching { ResourcesCompat.getFont(appContext, R.font.noto_nastaliq_urdu) }.getOrNull()
    }

    fun generateCustomerReport(
        milkmanName: String,
        customer: Customer,
        records: List<DeliveryRecord>,
        payments: List<Payment>,
        month: Calendar,
        isUrdu: Boolean = false,
        previousBalance: Double = 0.0
    ): File? {
        val pdfDocument = PdfDocument()
        val pageWidth = 595
        val pageHeight = 842

        var pageNumber = 1
        var page = pdfDocument.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
        var canvas = page.canvas
        val paint = android.text.TextPaint()
        val accentColor = 0xFF4CAF50.toInt() // GrassGreen

        /** Base typeface for the document language. */
        fun face(style: Int): Typeface =
            if (isUrdu && urduTypeface != null) Typeface.create(urduTypeface, style)
            else Typeface.create(Typeface.DEFAULT, style)

        /**
         * Draws a single line of text.
         *
         * Raw `Canvas.drawText` does not run the complex-script/bidi layout that Urdu needs,
         * so Urdu strings go through [StaticLayout] (which shapes and orders them correctly).
         */
        fun line(text: String, x: Float, baselineY: Float, maxWidth: Int = pageWidth - x.toInt() - 40) {
            if (!isUrdu) {
                canvas.drawText(text, x, baselineY, paint)
                return
            }
            val width = maxWidth.coerceAtLeast(40)
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .setLineSpacing(0f, 1f)
                .build()
            canvas.save()
            canvas.translate(x, baselineY - layout.getLineBaseline(0))
            layout.draw(canvas)
            canvas.restore()
        }

        fun money(value: Double): String = String.format(Locale.ENGLISH, "%.0f", value)

        try {
            // ---------- Page 1 header -----------------------------------------
            paint.color = accentColor
            canvas.drawRect(0f, 0f, pageWidth.toFloat(), 120f, paint)

            paint.color = Color.WHITE
            paint.textSize = 32f
            paint.typeface = face(Typeface.BOLD)
            line(milkmanName.uppercase(), 40f, 65f)

            paint.textSize = 12f
            paint.typeface = face(Typeface.NORMAL)
            paint.letterSpacing = 0.1f
            val monthStr = SimpleDateFormat("MMMM yyyy", if (isUrdu) Locale("ur") else Locale.ENGLISH).format(month.time)
            val titleStr = if (isUrdu) "ماہانہ رپورٹ - $monthStr" else "MONTHLY MILK STATEMENT - $monthStr"
            line(titleStr, 40f, 95f)
            paint.letterSpacing = 0f

            // ---------- Customer info card ------------------------------------
            paint.color = Color.rgb(245, 245, 245)
            canvas.drawRoundRect(40f, 150f, 555f, 220f, 8f, 8f, paint)

            paint.color = Color.BLACK
            paint.textSize = 20f
            paint.typeface = face(Typeface.BOLD)
            line(customer.name, 60f, 185f)

            paint.textSize = 12f
            paint.typeface = face(Typeface.NORMAL)
            paint.color = Color.GRAY
            val localityLabel = if (isUrdu) "علاقہ: ${customer.locality}" else "Locality: ${customer.locality}"
            line(localityLabel, 60f, 205f)

            paint.color = Color.rgb(100, 100, 100)
            val generatedLabel = if (isUrdu) "تاریخ اخراج: " else "Statement Date: "
            val genDate = SimpleDateFormat("dd MMM yyyy", Locale.ENGLISH).format(Date())
            line(generatedLabel + genDate, 400f, 185f)

            // ---------- Ledger table ------------------------------------------
            val headers = if (isUrdu) listOf("تاریخ", "تفصیل", "مقدار", "رقم") else listOf("DATE", "DESCRIPTION", "QUANTITY", "AMOUNT (Rs.)")

            fun drawTableHeader(top: Float) {
                paint.color = accentColor
                canvas.drawRect(40f, top, 555f, top + 35f, paint)
                paint.color = Color.WHITE
                paint.textSize = 11f
                paint.typeface = face(Typeface.BOLD)
                line(headers[0], 60f, top + 22f, 80)
                line(headers[1], 150f, top + 22f, 190)
                line(headers[2], 350f, top + 22f, 90)
                line(headers[3], 450f, top + 22f, 95)
                paint.typeface = face(Typeface.NORMAL)
                paint.color = Color.BLACK
                paint.textSize = 11f
            }

            // Rows start below the table header.
            var y = 310f

            fun newLedgerPage() {
                pdfDocument.finishPage(page)
                pageNumber++
                page = pdfDocument.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
                canvas = page.canvas
                y = 60f
                drawTableHeader(y)
                y += 60f
            }

            fun newSummaryPage() {
                pdfDocument.finishPage(page)
                pageNumber++
                page = pdfDocument.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
                canvas = page.canvas
                y = 100f
            }

            // ---------- Ledger logic ------------------------------------------
            val recordsInMonth = records.filter { isSameMonth(it.date, month) }
            val paymentsInMonth = payments.filter { isSameMonth(it.date, month) }

            val ledgerEntries = (recordsInMonth.map { Triple(it.date, it.type, it.quantity to it.amount) } +
                paymentsInMonth.map { Triple(it.date, "Payment", 0.0 to it.amount) })
                .sortedBy { it.first }

            drawTableHeader(250f)
            y += 60f
            paint.typeface = face(Typeface.NORMAL)
            paint.color = Color.BLACK
            paint.textSize = 11f

            ledgerEntries.forEachIndexed { index, entry ->
                val (date, label, values) = entry
                // Start a new page instead of dropping the row: a normal month has 25-40
                // entries, and silently omitting them made the printed statement disagree
                // with its own totals.
                if (y > 750f) newLedgerPage()

                // Zebra striping
                if (index % 2 == 1) {
                    paint.color = Color.rgb(250, 250, 250)
                    canvas.drawRect(40f, y - 18f, 555f, y + 8f, paint)
                }

                paint.color = Color.BLACK
                val (qty, amount) = values
                val dateStr = SimpleDateFormat("dd MMM", Locale.ENGLISH).format(Date(date))
                line(dateStr, 60f, y, 80)

                val typeLabel = when (label) {
                    "Delivered" -> if (isUrdu) "ڈیلیوری" else "Milk Delivery"
                    "Extra" -> if (isUrdu) "اضافی" else "Extra Milk"
                    "Naga" -> if (isUrdu) "ناغہ" else "Off Day (Naga)"
                    "Payment" -> if (isUrdu) "ادائیگی" else "Payment Received"
                    else -> label
                }

                if (label == "Payment") {
                    paint.color = Color.rgb(0, 100, 0) // Green for payments received
                    line(typeLabel, 150f, y, 190)
                    line("-", 350f, y, 90)
                    line(money(amount), 450f, y, 95)
                } else {
                    paint.color = Color.BLACK
                    line(typeLabel, 150f, y, 190)
                    line(String.format(Locale.ENGLISH, "%.1f", qty), 350f, y, 90)
                    line(money(amount), 450f, y, 95)
                }

                y += 24f
                paint.color = Color.rgb(235, 235, 235)
                canvas.drawLine(40f, y - 12f, 555f, y - 12f, paint)
                paint.color = Color.BLACK
            }

            // ---------- Summary ------------------------------------------------
            y += 30f
            if (y > 700f) newSummaryPage()

            paint.color = Color.rgb(240, 245, 240)
            canvas.drawRect(350f, y - 20f, 555f, y + 80f, paint)

            paint.color = Color.BLACK
            paint.textSize = 12f
            paint.typeface = face(Typeface.NORMAL)

            val currentBill = recordsInMonth.sumOf { it.amount }
            val currentPaid = paymentsInMonth.sumOf { it.amount }
            val totalPayable = previousBalance + currentBill - currentPaid

            val prevBalanceLabel = if (isUrdu) "پچھلا بقایا:" else "Prev. Balance:"
            val billLabel = if (isUrdu) "اس مہینے کا بل:" else "Monthly Bill:"
            val paidLabel = if (isUrdu) "ادائیگی:" else "Amt. Paid:"
            val balanceLabelLabel = if (isUrdu) "کل واجب الادا:" else "Total Payable:"

            line(prevBalanceLabel, 365f, y, 110)
            line(money(previousBalance), 480f, y, 65)

            y += 18f
            line(billLabel, 365f, y, 110)
            line(money(currentBill), 480f, y, 65)

            y += 18f
            line(paidLabel, 365f, y, 110)
            line(money(currentPaid), 480f, y, 65)

            y += 25f
            paint.textSize = 14f
            paint.typeface = face(Typeface.BOLD)
            paint.color = accentColor
            line(balanceLabelLabel, 365f, y, 110)
            line(money(totalPayable), 480f, y, 65)

            // Final stamp / thank you
            paint.color = Color.rgb(180, 180, 180)
            paint.textSize = 10f
            paint.typeface = face(Typeface.ITALIC)
            val footerMsg = if (isUrdu) "شکریہ! آپ کے تعاون کا شکریہ۔" else "Thank you for your business!"
            line(footerMsg, 40f, 810f)

            pdfDocument.finishPage(page)

            val dir = File(appContext.cacheDir, "reports")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "Report_${customer.id}_${System.currentTimeMillis()}.pdf")
            // `.use` closes the stream; writeTo() does not.
            file.outputStream().use { pdfDocument.writeTo(it) }
            return file
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        } finally {
            pdfDocument.close()
        }
    }

    private fun isSameMonth(date1: Long, cal2: Calendar): Boolean {
        val cal1 = Calendar.getInstance().apply { timeInMillis = date1 }
        return cal1.get(Calendar.YEAR) == cal2.get(Calendar.YEAR) &&
            cal1.get(Calendar.MONTH) == cal2.get(Calendar.MONTH)
    }
}
