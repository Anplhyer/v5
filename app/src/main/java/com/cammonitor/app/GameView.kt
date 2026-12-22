package com.cammonitor.app

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

class GameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback, Runnable {

    interface Listener {
        fun onLevelComplete(level: Int)
        fun onGameOver(score: Int, level: Int)
        fun onVictory(score: Int)
    }

    var listener: Listener? = null
    var playerName: String = "Piloto"

    private var gameThread: Thread? = null
    @Volatile private var running = false
    private val holderLock = Any()

    // Game state
    private var screenW = 0f
    private var screenH = 0f
    private var playerX = 0f
    private var playerY = 0f
    private val playerSize = 56f
    private var score = 0
    private var lives = 3
    private var level = 1
    private val maxLevel = 10
    private var levelKills = 0
    private var killsToNextLevel = 8
    private var gameState = STATE_PLAYING // playing, levelup, gameover, victory

    private val enemies = mutableListOf<Enemy>()
    private val bullets = mutableListOf<Bullet>()
    private val obstacles = mutableListOf<Obstacle>()
    private val particles = mutableListOf<Particle>()
    private val stars = mutableListOf<Star>()

    private var lastEnemySpawn = 0L
    private var lastObstacleSpawn = 0L
    private var lastShot = 0L
    private var levelUpTimer = 0L
    private var touchX = -1f
    private var isTouching = false

    // Difficulty per level
    private fun enemySpawnInterval() = max(350L, 1100L - level * 70L)
    private fun enemySpeed() = 3.5f + level * 0.9f
    private fun obstacleSpeed() = 2.8f + level * 0.7f
    private fun obstacleSpawnInterval() = max(900L, 2200L - level * 110L)
    private fun enemiesPerLevel() = 6 + level * 2

    // Paints
    private val bgPaint = Paint().apply { color = Color.parseColor("#0B0B15") }
    private val playerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#8B5CF6") }
    private val playerCockpitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#22D3EE") }
    private val playerWingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#A78BFA") }
    private val playerEnginePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F472B6") }
    private val enemyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#EF4444") }
    private val enemyEyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FECACA") }
    private val bulletPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#22D3EE") }
    private val obstaclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F59E0B") }
    private val obstacleDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#B45309") }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 42f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val smallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C4B5FD")
        textSize = 32f
    }
    private val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E9D5FF")
        textSize = 36f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        holder.addCallback(this)
        isFocusable = true
    }

    fun startGame() {
        score = 0
        lives = 3
        level = 1
        levelKills = 0
        killsToNextLevel = enemiesPerLevel()
        enemies.clear()
        bullets.clear()
        obstacles.clear()
        particles.clear()
        gameState = STATE_PLAYING
        lastEnemySpawn = System.currentTimeMillis()
        lastObstacleSpawn = System.currentTimeMillis()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        running = true
        gameThread = Thread(this).also { it.start() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        screenW = width.toFloat()
        screenH = height.toFloat()
        playerX = screenW / 2
        playerY = screenH - 160f
        if (stars.isEmpty()) {
            repeat(60) {
                stars.add(
                    Star(
                        x = Random.nextFloat() * screenW,
                        y = Random.nextFloat() * screenH,
                        speed = 1.5f + Random.nextFloat() * 3f,
                        size = 1.5f + Random.nextFloat() * 2.5f,
                        alpha = 80 + Random.nextInt(175)
                    )
                )
            }
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        running = false
        try {
            gameThread?.join(800)
        } catch (_: Exception) {}
        gameThread = null
    }

    override fun run() {
        var lastTime = System.nanoTime()
        while (running) {
            val now = System.nanoTime()
            val dt = ((now - lastTime) / 1_000_000_000f).coerceAtMost(0.033f)
            lastTime = now

            update(dt)
            drawFrame()

            try {
                Thread.sleep(12)
            } catch (_: Exception) {}
        }
    }

    private fun update(dt: Float) {
        if (screenW <= 0) return

        // Stars
        for (s in stars) {
            s.y += s.speed
            if (s.y > screenH) {
                s.y = 0f
                s.x = Random.nextFloat() * screenW
            }
        }

        if (gameState == STATE_LEVELUP) {
            if (System.currentTimeMillis() - levelUpTimer > 1800) {
                gameState = STATE_PLAYING
                enemies.clear()
                obstacles.clear()
                bullets.clear()
            }
            updateParticles(dt)
            return
        }

        if (gameState != STATE_PLAYING) {
            updateParticles(dt)
            return
        }

        // Player movement (follow touch)
        if (isTouching && touchX >= 0) {
            val target = touchX
            playerX += (target - playerX) * 0.22f
            playerX = playerX.coerceIn(playerSize, screenW - playerSize)
        }

        val now = System.currentTimeMillis()

        // Auto shoot
        if (now - lastShot > 280) {
            bullets.add(Bullet(playerX, playerY - playerSize * 0.6f, -18f))
            lastShot = now
        }

        // Spawn enemies
        if (now - lastEnemySpawn > enemySpawnInterval()) {
            val x = playerSize + Random.nextFloat() * (screenW - playerSize * 2)
            enemies.add(Enemy(x, -40f, enemySpeed() + Random.nextFloat() * 1.5f, 28f + level))
            lastEnemySpawn = now
        }

        // Spawn obstacles
        if (now - lastObstacleSpawn > obstacleSpawnInterval()) {
            val x = 40f + Random.nextFloat() * (screenW - 80f)
            obstacles.add(Obstacle(x, -50f, obstacleSpeed(), 36f + Random.nextFloat() * 20f))
            lastObstacleSpawn = now
        }

        // Update bullets
        val bulletIt = bullets.iterator()
        while (bulletIt.hasNext()) {
            val b = bulletIt.next()
            b.y += b.vy
            if (b.y < -20) bulletIt.remove()
        }

        // Update enemies
        val enemyIt = enemies.iterator()
        while (enemyIt.hasNext()) {
            val e = enemyIt.next()
            e.y += e.speed
            // slight horizontal drift
            e.x += e.drift
            if (e.x < e.size) e.drift = abs(e.drift)
            if (e.x > screenW - e.size) e.drift = -abs(e.drift)

            if (e.y > screenH + 40) {
                enemyIt.remove()
                continue
            }

            // Collision with player
            if (dist(playerX, playerY, e.x, e.y) < playerSize * 0.55f + e.size * 0.5f) {
                enemyIt.remove()
                spawnExplosion(e.x, e.y, Color.parseColor("#EF4444"))
                hitPlayer()
                continue
            }

            // Collision with bullets
            val bIt = bullets.iterator()
            while (bIt.hasNext()) {
                val b = bIt.next()
                if (dist(b.x, b.y, e.x, e.y) < e.size * 0.7f) {
                    bIt.remove()
                    enemyIt.remove()
                    score += 10 + level * 2
                    levelKills++
                    spawnExplosion(e.x, e.y, Color.parseColor("#F472B6"))
                    checkLevelProgress()
                    break
                }
            }
        }

        // Update obstacles
        val obsIt = obstacles.iterator()
        while (obsIt.hasNext()) {
            val o = obsIt.next()
            o.y += o.speed
            if (o.y > screenH + 50) {
                obsIt.remove()
                continue
            }
            if (dist(playerX, playerY, o.x, o.y) < playerSize * 0.5f + o.size * 0.45f) {
                obsIt.remove()
                spawnExplosion(o.x, o.y, Color.parseColor("#F59E0B"))
                hitPlayer()
            }
        }

        updateParticles(dt)
    }

    private fun checkLevelProgress() {
        if (levelKills >= killsToNextLevel) {
            if (level >= maxLevel) {
                gameState = STATE_VICTORY
                listener?.onVictory(score)
            } else {
                level++
                levelKills = 0
                killsToNextLevel = enemiesPerLevel()
                lives = min(5, lives + 1) // small reward
                gameState = STATE_LEVELUP
                levelUpTimer = System.currentTimeMillis()
                listener?.onLevelComplete(level)
            }
        }
    }

    private fun hitPlayer() {
        lives--
        spawnExplosion(playerX, playerY, Color.parseColor("#8B5CF6"))
        if (lives <= 0) {
            gameState = STATE_GAMEOVER
            listener?.onGameOver(score, level)
        }
    }

    private fun spawnExplosion(x: Float, y: Float, color: Int) {
        repeat(12) {
            val angle = Random.nextFloat() * 6.28f
            val speed = 2f + Random.nextFloat() * 6f
            particles.add(
                Particle(
                    x, y,
                    Math.cos(angle.toDouble()).toFloat() * speed,
                    Math.sin(angle.toDouble()).toFloat() * speed,
                    12 + Random.nextInt(10),
                    color
                )
            )
        }
    }

    private fun updateParticles(dt: Float) {
        val it = particles.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p.x += p.vx
            p.y += p.vy
            p.life--
            if (p.life <= 0) it.remove()
        }
    }

    private fun drawFrame() {
        var canvas: Canvas? = null
        try {
            canvas = holder.lockCanvas()
            if (canvas != null) {
                synchronized(holderLock) {
                    render(canvas)
                }
            }
        } catch (_: Exception) {
        } finally {
            if (canvas != null) {
                try {
                    holder.unlockCanvasAndPost(canvas)
                } catch (_: Exception) {}
            }
        }
    }

    private fun render(canvas: Canvas) {
        canvas.drawRect(0f, 0f, screenW, screenH, bgPaint)

        // Stars
        for (s in stars) {
            starPaint.color = Color.argb(s.alpha, 200, 200, 255)
            canvas.drawCircle(s.x, s.y, s.size, starPaint)
        }

        if (gameState == STATE_PLAYING || gameState == STATE_LEVELUP) {
            // Obstacles
            for (o in obstacles) {
                drawObstacle(canvas, o)
            }
            // Enemies
            for (e in enemies) {
                drawEnemy(canvas, e)
            }
            // Bullets
            for (b in bullets) {
                canvas.drawCircle(b.x, b.y, 7f, bulletPaint)
                canvas.drawCircle(b.x, b.y, 3f, playerCockpitPaint)
            }
            // Player
            drawPlayer(canvas, playerX, playerY)
        }

        // Particles
        for (p in particles) {
            particlePaint.color = p.color
            particlePaint.alpha = (p.life * 12).coerceIn(0, 255)
            canvas.drawCircle(p.x, p.y, 4f, particlePaint)
        }

        // HUD
        canvas.drawText("Lv $level/10", 28f, 56f, hudPaint)
        canvas.drawText("Score $score", 28f, 100f, smallTextPaint)
        canvas.drawText("❤ $lives", screenW - 140f, 56f, hudPaint)
        canvas.drawText(playerName, screenW - 28f - smallTextPaint.measureText(playerName), 100f, smallTextPaint)

        // Progress bar to next level
        if (gameState == STATE_PLAYING) {
            val barW = screenW - 56f
            val progress = levelKills.toFloat() / killsToNextLevel
            val barPaint = Paint().apply { color = Color.parseColor("#1E1B4B") }
            val fillPaint = Paint().apply { color = Color.parseColor("#8B5CF6") }
            canvas.drawRoundRect(28f, screenH - 36f, 28f + barW, screenH - 22f, 8f, 8f, barPaint)
            canvas.drawRoundRect(28f, screenH - 36f, 28f + barW * progress, screenH - 22f, 8f, 8f, fillPaint)
        }

        when (gameState) {
            STATE_LEVELUP -> {
                val msg = "FASE $level"
                textPaint.textSize = 64f
                val tw = textPaint.measureText(msg)
                canvas.drawText(msg, (screenW - tw) / 2, screenH / 2, textPaint)
                smallTextPaint.textSize = 34f
                val sub = "Mais rápido. Mais naves."
                val sw = smallTextPaint.measureText(sub)
                canvas.drawText(sub, (screenW - sw) / 2, screenH / 2 + 50, smallTextPaint)
            }
            STATE_GAMEOVER -> {
                textPaint.textSize = 58f
                val msg = "GAME OVER"
                val tw = textPaint.measureText(msg)
                canvas.drawText(msg, (screenW - tw) / 2, screenH / 2 - 20, textPaint)
                smallTextPaint.textSize = 36f
                val sub = "Score: $score  •  Toque para reiniciar"
                val sw = smallTextPaint.measureText(sub)
                canvas.drawText(sub, (screenW - sw) / 2, screenH / 2 + 40, smallTextPaint)
            }
            STATE_VICTORY -> {
                textPaint.textSize = 58f
                val msg = "VOCÊ VENCEU!"
                val tw = textPaint.measureText(msg)
                canvas.drawText(msg, (screenW - tw) / 2, screenH / 2 - 20, textPaint)
                smallTextPaint.textSize = 36f
                val sub = "Score final: $score"
                val sw = smallTextPaint.measureText(sub)
                canvas.drawText(sub, (screenW - sw) / 2, screenH / 2 + 40, smallTextPaint)
            }
        }
    }

    private fun drawPlayer(canvas: Canvas, x: Float, y: Float) {
        val path = Path()
        // Body (triangle ship)
        path.moveTo(x, y - 32)
        path.lineTo(x + 26, y + 28)
        path.lineTo(x, y + 14)
        path.lineTo(x - 26, y + 28)
        path.close()
        canvas.drawPath(path, playerPaint)

        // Wings
        val wing = Path()
        wing.moveTo(x - 18, y + 8)
        wing.lineTo(x - 38, y + 22)
        wing.lineTo(x - 16, y + 16)
        wing.close()
        canvas.drawPath(wing, playerWingPaint)

        val wing2 = Path()
        wing2.moveTo(x + 18, y + 8)
        wing2.lineTo(x + 38, y + 22)
        wing2.lineTo(x + 16, y + 16)
        wing2.close()
        canvas.drawPath(wing2, playerWingPaint)

        // Cockpit
        canvas.drawCircle(x, y - 6, 8f, playerCockpitPaint)
        // Engine
        canvas.drawCircle(x, y + 24, 5f, playerEnginePaint)
    }

    private fun drawEnemy(canvas: Canvas, e: Enemy) {
        // Inverted triangle / UFO style
        val path = Path()
        path.moveTo(e.x, e.y + e.size * 0.5f)
        path.lineTo(e.x + e.size * 0.55f, e.y - e.size * 0.35f)
        path.lineTo(e.x - e.size * 0.55f, e.y - e.size * 0.35f)
        path.close()
        canvas.drawPath(path, enemyPaint)
        canvas.drawCircle(e.x, e.y - 4, 6f, enemyEyePaint)
    }

    private fun drawObstacle(canvas: Canvas, o: Obstacle) {
        // Asteroid-like rock
        canvas.drawCircle(o.x, o.y, o.size * 0.5f, obstaclePaint)
        canvas.drawCircle(o.x - o.size * 0.15f, o.y - o.size * 0.1f, o.size * 0.2f, obstacleDarkPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                isTouching = true
                touchX = event.x
                if (gameState == STATE_GAMEOVER || gameState == STATE_VICTORY) {
                    startGame()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isTouching = false
            }
        }
        return true
    }

    private fun dist(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x1 - x2
        val dy = y1 - y2
        return Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
    }

    fun stopGame() {
        running = false
    }

    companion object {
        private const val STATE_PLAYING = 0
        private const val STATE_LEVELUP = 1
        private const val STATE_GAMEOVER = 2
        private const val STATE_VICTORY = 3
    }

    private data class Enemy(
        var x: Float,
        var y: Float,
        var speed: Float,
        var size: Float,
        var drift: Float = (Random.nextFloat() - 0.5f) * 2.5f
    )

    private data class Bullet(var x: Float, var y: Float, var vy: Float)
    private data class Obstacle(var x: Float, var y: Float, var speed: Float, var size: Float)
    private data class Particle(
        var x: Float, var y: Float,
        var vx: Float, var vy: Float,
        var life: Int, val color: Int
    )
    private data class Star(
        var x: Float, var y: Float,
        var speed: Float, var size: Float, var alpha: Int
    )
}
