-- ============================================================================
-- air-shifter.lua - RPM-based automatic air shifter (upshift only)
-- Impact ECU (hd81), Milwaukee-Eight Gen2, Lima (also runs on Kansas).
-- FULL SETUP GUIDE: air-shifter.md next to this file (kept out of the script
-- because the hd81 Lua field holds only 23000 characters).
--
-- At the shift RPM for the current gear (AirShiftRpm curve minus airShiftEarly)
-- the script requests Shift Torque Reduction and energizes the solenoid in the
-- same tick; the solenoid follows the ECU cut, so the Shift Torque Reduction
-- Time table is also the solenoid on-time. The gear comes from the gear sensor
-- voltage (pin 78) and this script's own windows (curves GearVoltLow /
-- GearVoltHigh); works for stock and neutral-down 6-speeds. A landing = 20 ms
-- inside the next gear's window. Never shifts without the cut, and only at or
-- above airShiftMinKph vehicle speed (0 = off; stops a shift while revving in
-- neutral at a standstill if a window is set wrong).
--
-- Needs: Shift Torque Reduction enabled, Activation Mode = Torque Reduction
-- Button, button pin NONE, limitTorqueReductionTime = yes (console:
-- set limitTorqueReductionTime 1 / burnconfig), the three curves above, Lua
-- Analog Inputs ADC #1 = 78 Gear Position, a vehicle speed reading, and Lua
-- settings airShiftEnable / airShiftMinApp / airShiftEarly / airShiftMaxMs /
-- airShiftMinKph.
-- Solenoid test: TunerStudio Lua Buttons -> Lua Button #1 = one 150 ms pulse,
-- engine off only.
-- Lua gauges: 1 gear volts, 3 state (7 = test pulse), 4 fire RPM, 5 last
-- fault, 6 script gear.
-- ============================================================================

setTickRate(300)

-- ---- placeholders and fixed constants --------------------------------------

-- PLACEHOLDER: Lua PWM channel for the solenoid. 0 = TS "Lua Script PWM
-- Outputs" output #0 (luaOutputPins1). Duty 0/1 drives the pin solid off/on.
local SOLENOID_CHANNEL = 0
local SOLENOID_PWM_FREQ = 100

-- Never auto-shift out of this gear (both gearboxes are 6-speed).
local TOP_GEAR = 6

-- OPTIONAL handlebar shift button. Same rules as auto-shift but ignores the
-- RPM curve; one shift per press.
--   nil  = no button
--   0..7 = TS "Lua Digital Inputs" Digital #1..#8 (hd81 offers Aux In Analog1,
--          Aux In Boost/Analog2/3, Aux In Flex and 32 Oil Pressure)
-- For a switch to ground set that input's "Mode #N" = PULLUP in TS.
local BUTTON_INPUT = nil
-- getAuxDigital() returns the raw pin level: a switch to ground reads false
-- when pressed.
local BUTTON_PRESSED_LEVEL = false
local BUTTON_DEBOUNCE_S = 0.02

-- Solenoid test: each click of TunerStudio "Lua Buttons" -> "Lua Button #1"
-- gives one TEST_PULSE_S pulse, engine off only (no cut is requested). Only
-- buttons #1-#4 work on Lima/Kansas firmware (#5-#10 are not counted).
local TEST_TS_BUTTON = 1
local TEST_PULSE_S = 0.15

-- OPTIONAL physical arm switch (e.g. for burnouts). To require one, set the
-- Lua digital input slot here, e.g.
--   local ARM_SWITCH_INPUT = 1   -- TS "Digital #2"
-- nil = no switch required. For a switch to ground set "Mode #N" = PULLUP.
local ARM_SWITCH_INPUT = nil
-- Raw pin level when the switch is ON (switch to ground with pull-up = false).
-- An input that is not assigned in TS counts as OFF.
local ARM_SWITCH_ON_LEVEL = false

local CURVE_NAME = "AirShiftRpm"
local CURVE_VOLT_LOW = "GearVoltLow"
local CURVE_VOLT_HIGH = "GearVoltHigh"
-- Gear position sensor: getAuxAnalog index (0 = TS aux analog input #1, which
-- every IWS hd81 tune maps to "78 Gear Position").
local GEAR_SENSOR_AUX = 0
-- Twist grip % below which the throttle counts as lifted (ends a lockout or a
-- skipped gear, and is needed once after enabling).
local LIFT_APP = 20
-- After a landed shift or a skipped gear, auto-shift in that gear needs RPM
-- this far below its fire point first.
local REARM_RPM_HYST = 300
-- The ECU evaluates the cut every 5 ms in an interrupt, so it confirms within
-- ~5 ms; a slow Lua tick only lengthens a no-cut pulse, it cannot cause a
-- false abort unless one Lua tick gap is longer than the whole cut time.
local CUT_CONFIRM_TIMEOUT_S = 0.010
-- Absolute solenoid ceiling, whatever airShiftMaxMs says.
local SOLENOID_HARD_MAX_S = 0.5
-- Cut request must stay low this long between shifts so the ECU restarts its
-- cut timer.
local REARM_GAP_S = 0.02
-- The voltage must stay in one gear's window this long before that gear
-- counts (landing, block release) ...
local GEAR_STABLE_S = 0.02
-- ... and this long before a shift may fire from it (a short spike that the
-- input filter stretches past 20 ms must not fire as the wrong gear).
local GEAR_FIRE_STABLE_S = 0.05
-- No steady gear for longer than this = a real reading gap (sensor-gap skip);
-- shorter glitches only delay the shift.
local GAP_MIN_S = 0.05
-- Script gear and the ECU's Detected Gear must disagree this long before the
-- console warning (once per Burn).
local MISMATCH_CHECK_S = 0.2

-- ---- state ------------------------------------------------------------------

-- state (Lua gauge 3) and fault (Lua gauge 5) codes; tables keep the
-- upvalue count of airShiftTick low
local ST = { OFF = 0, IDLE = 1, READY = 2, FIRED = 3, SHIFTING = 4, WAIT_LAND = 5, LOCKOUT = 6, TEST = 7 }
local FAULT = { NONE = 0, NO_CUT = 1, NO_LAND = 2, MAX_TIME = 3, CUT_NOT_ARMED = 4, ROLL_OFF = 5, GEAR_GAP = 6 }

local state = ST.OFF
local lastFault = FAULT.NONE
local solenoidOn = false
local latchedGear = 0
local rolledOff = false
-- gear in which auto-shift waits for an RPM drop or a lift (-1 = none)
local blockedGear = -1
local needLift = true
local lastGear = -1
-- last gear 1..TOP_GEAR the window logic was sure of (for the sensor-gap skip)
local lastKnownGear = 0
local mismatchPrinted = false
local lastEcuGear = -2
-- TS test button click count seen last tick (nil until the first tick)
local lastTestCount = nil
local testReturnState = ST.IDLE
local buttonWasPressed = false

local shiftTimer = Timer.new()
local releaseTimer = Timer.new()
local gearTimer = Timer.new()
local gapTimer = Timer.new()
local mismatchTimer = Timer.new()
local buttonDebounce = SignalDebounce.new(BUTTON_DEBOUNCE_S)

-- configuration: curve indexes are looked up on Burn; settings, curve values
-- and the Torque Reduction values are read live
local cfgVersion = -1
local curveIdx = nil
local voltLowIdx = nil
local voltHighIdx = nil
local minApp = 90
local earlyRpm = 0
local maxShiftS = 0.35
local minKph = 10

-- Lua Script Settings, read every tick so TunerStudio edits apply without a
-- Burn. Returns true when auto-shift is enabled and the settings are usable.
local function readSettings()
	minApp = findSetting("airShiftMinApp", 90)
	earlyRpm = findSetting("airShiftEarly", 0)
	minKph = findSetting("airShiftMinKph", 10)
	local maxMs = findSetting("airShiftMaxMs", 350)
	maxShiftS = maxMs / 1000
	-- minApp must sit above the lift threshold, or lockouts and skips release
	-- while the grip is still in the armed range
	return findSetting("airShiftEnable", 0) > 0.5 and maxMs >= 50 and minApp > LIFT_APP
end

-- Gear 1..TOP_GEAR whose voltage window contains volts, or 0 (between windows,
-- neutral, or no reading).
local function gearFromVolts(volts)
	if volts == nil then
		return 0
	end
	for g = 1, TOP_GEAR do
		local low = curve(voltLowIdx, g)
		local high = curve(voltHighIdx, g)
		if high > low and volts >= low and volts <= high then
			return g
		end
	end
	return 0
end

-- Console warnings for empty or overlapping gear voltage windows.
local function checkWindows()
	for g = 1, TOP_GEAR do
		local low = curve(voltLowIdx, g)
		local high = curve(voltHighIdx, g)
		if high <= low then
			print("AirShift: WARNING - gear " .. g .. " voltage window is empty (" .. CURVE_VOLT_LOW .. " >= " .. CURVE_VOLT_HIGH .. "), that gear is never seen")
		end
		for h = g + 1, TOP_GEAR do
			local lowH = curve(voltLowIdx, h)
			local highH = curve(voltHighIdx, h)
			if high > low and highH > lowH and lowH <= high and low <= highH then
				print("AirShift: WARNING - voltage windows of gears " .. g .. " and " .. h .. " touch or overlap - leave a gap so a transit reads as gear 0")
			end
		end
	end
end

-- Runs at start and after every Burn: curve lookup and console diagnostics.
local function readConfig()
	curveIdx = findCurveIndex(CURVE_NAME)
	voltLowIdx = findCurveIndex(CURVE_VOLT_LOW)
	voltHighIdx = findCurveIndex(CURVE_VOLT_HIGH)
	readSettings()
	if curveIdx == nil then
		print("AirShift: DISABLED - no script curve named " .. CURVE_NAME)
	end
	if voltLowIdx == nil or voltHighIdx == nil then
		print("AirShift: DISABLED - need script curves named " .. CURVE_VOLT_LOW .. " and " .. CURVE_VOLT_HIGH)
	else
		checkWindows()
	end
	if getAuxAnalog(GEAR_SENSOR_AUX) == nil then
		print("AirShift: WARNING - no gear sensor reading (Lua Analog Inputs ADC #1 = 78 Gear Position?), no shift will fire")
	end
	if minKph > 0 and getSensor("VehicleSpeed") == nil then
		print("AirShift: WARNING - no vehicle speed reading right now; auto-shift needs >= " .. math.floor(minKph) .. " km/h (airShiftMinKph)")
	end
	if minApp <= LIFT_APP then
		print("AirShift: DISABLED - airShiftMinApp must be above " .. LIFT_APP)
	end
	mismatchPrinted = false
	if maxShiftS < 0.05 then
		print("AirShift: DISABLED - airShiftMaxMs must be at least 50")
	end
	if getCalibration("torqueReductionEnabled") ~= 1 then
		print("AirShift: WARNING - Shift Torque Reduction is off, no shift will fire")
	end
	if getCalibration("limitTorqueReductionTime") ~= 1 then
		print("AirShift: WARNING - limitTorqueReductionTime is off, no shift will fire (console: set limitTorqueReductionTime 1, burnconfig)")
	end
	print("AirShift: config minApp " .. math.floor(minApp) .. " early " .. math.floor(earlyRpm) .. " maxMs " .. math.floor(maxShiftS * 1000) .. " minKph " .. math.floor(minKph))
end

-- Fire RPM for gear g (AirShiftRpm curve minus airShiftEarly), 0 = no
-- auto-shift out of that gear.
local function fireRpmFor(g)
	if curveIdx == nil or g < 1 or g >= TOP_GEAR then
		return 0
	end
	local shiftRpm = curve(curveIdx, g)
	if shiftRpm > 0 then
		return shiftRpm - earlyRpm
	end
	return 0
end

-- Mirrors the ECU's own shift-cut arming checks, read live.
local function cutCanHappen(rpm, app, clt)
	if getCalibration("torqueReductionEnabled") ~= 1 then
		return false
	end
	if getCalibration("limitTorqueReductionTime") ~= 1 then
		return false
	end
	if rpm < getCalibration("torqueReductionArmingRpm") then
		return false
	end
	if app == nil or app < getCalibration("torqueReductionArmingApp") then
		return false
	end
	local minClt = getCalibration("torqueReductionActivationTemperature")
	if minClt ~= 0 and clt < minClt then
		return false
	end
	-- the ECU ignores the Lua request when a Torque Reduction Button pin is set
	if getOutput("isTorqueReductionTriggerPinValid") ~= 0 then
		return false
	end
	return true
end

local function fire(gear)
	setTorqueReductionState(true)
	setPwmDuty(SOLENOID_CHANNEL, 1)
	solenoidOn = true
	shiftTimer:reset()
	latchedGear = gear
	rolledOff = false
	state = ST.FIRED
end

local function release()
	setPwmDuty(SOLENOID_CHANNEL, 0)
	setTorqueReductionState(false)
	if solenoidOn then
		releaseTimer:reset()
	end
	solenoidOn = false
end

local function lockout(fault, reason)
	release()
	lastFault = fault
	state = ST.LOCKOUT
	-- the gear must be seen steady again before the sensor-gap skip can apply
	lastKnownGear = 0
	print("AirShift: " .. reason .. " (from gear " .. latchedGear .. ") - locked out until twist grip < " .. LIFT_APP .. "%")
end

-- Solenoid test (TS Lua Button #1). Returns true while the test owns the
-- solenoid, so the shift logic skips that tick.
local function handleTest(rpm)
	local count = getTsButtonCount(TEST_TS_BUTTON)
	local pressed = lastTestCount ~= nil and count ~= lastTestCount
	lastTestCount = count
	if state == ST.TEST then
		if shiftTimer:getElapsedSeconds() > TEST_PULSE_S or rpm >= 1 then
			release()
			state = testReturnState
		end
		return true
	end
	if pressed then
		if rpm >= 1 or state == ST.FIRED or state == ST.SHIFTING or state == ST.WAIT_LAND then
			print("AirShift: solenoid test ignored - engine must be off")
		else
			-- a lockout (or a disabled script) survives the test; anything else
			-- comes back as not armed
			if state == ST.LOCKOUT or state == ST.OFF then
				testReturnState = state
			else
				testReturnState = ST.IDLE
			end
			setPwmDuty(SOLENOID_CHANNEL, 1)
			solenoidOn = true
			shiftTimer:reset()
			state = ST.TEST
			print("AirShift: solenoid test pulse")
			return true
		end
	end
	return false
end

local function isCutActive()
	return getOutput("isFlatShiftConditionSatisfied") == 1
end

function airShiftTick()
	-- 1. Solenoid time limit first: plain timer check that cannot fail, so it
	--    still runs if something later in this function errors every tick.
	local limitS = math.min(maxShiftS, SOLENOID_HARD_MAX_S)
	if state == ST.TEST then
		limitS = TEST_PULSE_S + 0.05
	end
	if solenoidOn and shiftTimer:getElapsedSeconds() > limitS then
		lockout(FAULT.MAX_TIME, "solenoid hit its time limit")
	end

	-- 2. Settings live; curve lookup and diagnostics after a Burn.
	local version = getGlobalConfigurationVersion()
	if version ~= cfgVersion then
		cfgVersion = version
		readConfig()
	end
	local active = readSettings() and curveIdx ~= nil and voltLowIdx ~= nil and voltHighIdx ~= nil

	-- 3. Inputs.
	local rpm = getSensor("Rpm") or 0
	local app = getSensor("DriverThrottleIntent")
	local clt = getSensor("Clt") or 0
	local volts = getAuxAnalog(GEAR_SENSOR_AUX)
	local gear = 0
	if voltLowIdx ~= nil and voltHighIdx ~= nil then
		gear = gearFromVolts(volts)
	end
	if volts ~= nil then
		setLuaGauge(1, volts)
	end
	if gear ~= lastGear then
		lastGear = gear
		gearTimer:reset()
	end
	local gearStable = gearTimer:getElapsedSeconds() >= GEAR_STABLE_S
	local gearFireStable = gearTimer:getElapsedSeconds() >= GEAR_FIRE_STABLE_S
	if gearStable and gear >= 1 then
		gapTimer:reset()
	end

	local buttonEdge = false
	if BUTTON_INPUT ~= nil then
		buttonDebounce:set(getAuxDigital(BUTTON_INPUT) == BUTTON_PRESSED_LEVEL)
		local pressed = buttonDebounce:get()
		buttonEdge = pressed and not buttonWasPressed
		buttonWasPressed = pressed
	end

	local switchOk = true
	if ARM_SWITCH_INPUT ~= nil then
		switchOk = getAuxDigital(ARM_SWITCH_INPUT) == ARM_SWITCH_ON_LEVEL
	end
	local appOk = app ~= nil and app >= minApp
	local lifted = app ~= nil and app < LIFT_APP
	-- neutral guard: only auto-shift while moving (airShiftMinKph 0 = off)
	local speed = getSensor("VehicleSpeed")
	local speedOk = minKph <= 0 or (speed ~= nil and speed >= minKph)

	local fireRpm = fireRpmFor(gear)

	-- A skipped gear / just-landed gear stays blocked until a lift, or until a
	-- steady real gear shows an RPM drop or a different gear (a brief excursion
	-- out of the window must not release it).
	if blockedGear ~= -1 then
		if lifted or (gearStable and gear >= 1 and (gear ~= blockedGear or fireRpm == 0 or rpm < fireRpm - REARM_RPM_HYST)) then
			blockedGear = -1
		end
	end

	-- Diagnostic (also while disabled, for setup): script gear vs the ECU's
	-- Detected Gear, which the cut tables use. Warns once per Burn when they
	-- disagree for MISMATCH_CHECK_S with both steady, outside a shift.
	if not mismatchPrinted and voltLowIdx ~= nil and voltHighIdx ~= nil then
		local ecuGearRaw = getSensor("DetectedGear")
		local ecuGear = -1
		if ecuGearRaw ~= nil then
			ecuGear = math.floor(ecuGearRaw + 0.5)
		end
		local inShift = state == ST.FIRED or state == ST.SHIFTING or state == ST.WAIT_LAND
		local agree = ecuGear == gear or (ecuGear == -1 and gear == 0)
		if inShift or agree or ecuGear ~= lastEcuGear or not gearStable then
			mismatchTimer:reset()
		elseif mismatchTimer:getElapsedSeconds() >= MISMATCH_CHECK_S then
			mismatchPrinted = true
			if ecuGear == -1 then
				print("AirShift: WARNING - no ECU Detected Gear but script gear " .. gear .. " - the cut tables need Gear Detection set up")
			else
				print("AirShift: WARNING - ECU Detected Gear " .. ecuGear .. " but script gear " .. gear .. " - check " .. CURVE_VOLT_LOW .. "/" .. CURVE_VOLT_HIGH .. " and the Gear Detection dialog")
			end
		end
		lastEcuGear = ecuGear
	end

	-- 4. State machine (the solenoid test, engine off only, comes first).
	if handleTest(rpm) then
		-- test pulse running: nothing else touches the solenoid this tick
	elseif not active then
		if state ~= ST.OFF then
			release()
			state = ST.OFF
		end
		needLift = true
		blockedGear = -1
		lastKnownGear = 0
	elseif state == ST.FIRED then
		if isCutActive() then
			state = ST.SHIFTING
		elseif shiftTimer:getElapsedSeconds() > CUT_CONFIRM_TIMEOUT_S then
			lockout(FAULT.NO_CUT, "ECU did not confirm the shift cut - check Activation Mode, Torque Reduction Button = NONE, time cells > 0")
		end
	elseif state == ST.SHIFTING then
		if not isCutActive() then
			-- cut finished (Torque Reduction time reached): solenoid off with it
			release()
			-- remember whether the rider rolled off the cut, for the fault code
			rolledOff = app == nil or app < getCalibration("torqueReductionArmingApp")
			state = ST.WAIT_LAND
		end
	elseif state == ST.WAIT_LAND then
		if gear == latchedGear + 1 then
			if gearStable and releaseTimer:getElapsedSeconds() > REARM_GAP_S then
				lastFault = FAULT.NONE
				-- next auto-shift waits for RPM to drop below the new fire point
				blockedGear = gear
				state = ST.IDLE
			end
		elseif lifted and releaseTimer:getElapsedSeconds() > REARM_GAP_S then
			-- rider lifted during the shift: end the wait without a fault
			state = ST.IDLE
		elseif shiftTimer:getElapsedSeconds() > maxShiftS then
			if rolledOff then
				lockout(FAULT.ROLL_OFF, "new gear not seen - twist grip rolled off mid-shift")
			else
				lockout(FAULT.NO_LAND, "new gear not seen")
			end
		end
	elseif state == ST.LOCKOUT then
		if lifted then
			state = ST.IDLE
		end
	else
		-- ST.OFF, ST.IDLE, ST.READY
		if needLift and lifted then
			needLift = false
		end
		-- like the enable, an arm switch turned on needs a lift before shifting
		if not switchOk then
			needLift = true
		end
		local armed = not needLift and appOk and switchOk and speedOk

		-- Sensor gap: RPM passed the fire point of the last known gear while
		-- there was no steady gear reading for over GAP_MIN_S -> skip that gear
		-- (same release rule as the cut-not-armed skip).
		if gearFireStable and gear >= 1 then
			lastKnownGear = gear
		elseif armed and lastKnownGear >= 1 and blockedGear ~= lastKnownGear and gapTimer:getElapsedSeconds() > GAP_MIN_S then
			local lastFireRpm = fireRpmFor(lastKnownGear)
			if lastFireRpm > 0 and rpm >= lastFireRpm then
				blockedGear = lastKnownGear
				lastFault = FAULT.GEAR_GAP
				print("AirShift: no gear reading at the shift point (last gear " .. lastKnownGear .. ") - skipping that gear until lift or RPM drop")
			end
		end

		if armed and gearFireStable and gear >= 1 and gear < TOP_GEAR then
			state = ST.READY
			local autoWant = fireRpm > 0 and rpm >= fireRpm and gear ~= blockedGear
			if buttonEdge or autoWant then
				if cutCanHappen(rpm, app, clt) then
					fire(gear)
				else
					lastFault = FAULT.CUT_NOT_ARMED
					if autoWant then
						-- skip this gear until a lift or an RPM drop
						blockedGear = gear
					end
					print("AirShift: shift skipped in gear " .. gear .. " - cut not armed (Torque Reduction enable, time limit, arming RPM/APP/temperature or button pin)")
				end
			end
		else
			state = ST.IDLE
		end
	end

	setLuaGauge(3, state)
	setLuaGauge(4, fireRpm)
	setLuaGauge(5, lastFault)
	setLuaGauge(6, gear)
end

function onTick()
	airShiftTick()
end

print("AirShift: loaded")

-- Must stay the LAST top-level statement: if the script fails to load after a
-- pin is claimed, that claim stays stuck until a power cycle.
startPwm(SOLENOID_CHANNEL, SOLENOID_PWM_FREQ, 0)
