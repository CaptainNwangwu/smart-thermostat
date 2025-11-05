package asu.cse564;

// File: src/main/java/app/Main.java

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Smart Thermostat + Integrated Home System — console skeleton.
 *
 * Rationale notes:
 * - Contracts & event bus isolate components (no cyclic deps, single-writer
 * outputs).
 * - Controllers react to inputs/events and emit commands, not state sharing.
 * - Console REPL enables quick experiments/tests.
 */

// ====== Eventing (decoupled I/O) ======

interface DomainEvent {
}

final class TemperatureChanged implements DomainEvent {
    public final double celsius;
    public final Instant at;

    TemperatureChanged(double celsius, Instant at) {
        this.celsius = celsius;
        this.at = at;
    }
}

final class ModeChanged implements DomainEvent {
    public enum Mode {
        OFF, HEAT, COOL, AUTO, FAN
    }

    public final Mode mode;
    public final Instant at;

    ModeChanged(Mode mode, Instant at) {
        this.mode = mode;
        this.at = at;
    }
}

final class TargetChanged implements DomainEvent {
    public final double targetC;
    public final Instant at;

    TargetChanged(double targetC, Instant at) {
        this.targetC = targetC;
        this.at = at;
    }
}

final class HVACCommand implements DomainEvent {
    public enum Cmd {
        OFF, HEAT_ON, COOL_ON, FAN_ON
    }

    public final Cmd cmd;
    public final Instant at;

    HVACCommand(Cmd cmd, Instant at) {
        this.cmd = cmd;
        this.at = at;
    }
}

final class Tick implements DomainEvent {
    public final Instant at;

    Tick(Instant at) {
        this.at = at;
    }
}

interface EventBus {
    <T extends DomainEvent> void subscribe(Class<T> type, Consumer<T> handler);

    void publish(DomainEvent event);
}

final class SimpleEventBus implements EventBus {
    private final Map<Class<?>, List<Consumer<?>>> routes = new ConcurrentHashMap<>();

    @Override
    public <T extends DomainEvent> void subscribe(Class<T> type, Consumer<T> handler) {
        routes.computeIfAbsent(type, k -> new ArrayList<>()).add(handler);
    }

    @Override
    public void publish(DomainEvent event) {
        // Why: synchronous delivery keeps the skeleton simple/deterministic.
        List<Consumer<?>> subs = routes.getOrDefault(event.getClass(), Collections.emptyList());
        for (Consumer<?> c : subs) {
            @SuppressWarnings("unchecked")
            Consumer<DomainEvent> h = (Consumer<DomainEvent>) c;
            h.accept(event);
        }
    }
}

// ====== Contracts (SRC-like separation) ======

interface Sensor {
    String id();
    // read-only outward data via events
}

interface Actuator {
    String id();

    void apply(HVACCommand cmd);
}

interface Controller {
    String id();
    // subscribes to inputs; emits outputs via bus
}

interface Clock {
    Instant now();

    LocalTime localTime();
}

final class SystemClock implements Clock {
    private final ZoneId zone;

    SystemClock(ZoneId zone) {
        this.zone = zone;
    }

    public Instant now() {
        return Instant.now();
    }

    public LocalTime localTime() {
        return LocalTime.now(zone);
    }
}

// ====== Devices ======

final class ThermometerSensor implements Sensor {
    private final String id;
    private double celsius;
    private final EventBus bus;
    private final Clock clock;

    ThermometerSensor(String id, double initialC, EventBus bus, Clock clock) {
        this.id = id;
        this.celsius = initialC;
        this.bus = bus;
        this.clock = clock;
    }

    public String id() {
        return id;
    }

    void setSimulatedTemperature(double c) {
        this.celsius = c;
        bus.publish(new TemperatureChanged(c, clock.now()));
    }

    double last() {
        return celsius;
    }
}

final class HVACActuatorImpl implements Actuator {
    private final String id;
    private HVACCommand.Cmd last = HVACCommand.Cmd.OFF;

    HVACActuatorImpl(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    @Override
    public void apply(HVACCommand cmd) {
        // Why: single-writer discipline; actuator is the only one mutating its output.
        this.last = cmd.cmd;
        // In a real system, send to hardware API here.
    }

    HVACCommand.Cmd lastCommand() {
        return last;
    }
}

// ====== Scheduling ======

final class ScheduleService {
    // Simple daily schedule: time -> targetC
    private final NavigableMap<LocalTime, Double> schedule = new TreeMap<>();

    void put(LocalTime time, double targetC) {
        schedule.put(time, targetC);
    }

    Optional<Double> targetFor(LocalTime t) {
        Map.Entry<LocalTime, Double> e = schedule.floorEntry(t);
        return Optional.ofNullable(e != null ? e.getValue() : null);
    }

    List<Map.Entry<LocalTime, Double>> entries() {
        return List.copyOf(schedule.entrySet());
    }
}

// ====== Controller ======

final class ThermostatController implements Controller {
    private final String id;
    private final EventBus bus;
    private final Clock clock;
    private final ScheduleService schedules;
    private ModeChanged.Mode mode = ModeChanged.Mode.AUTO;
    private double targetC = 21.0; // default
    private Double lastTemp = null;

    ThermostatController(String id, EventBus bus, Clock clock, ScheduleService schedules) {
        this.id = id;
        this.bus = bus;
        this.clock = clock;
        this.schedules = schedules;
        wire();
    }

    public String id() {
        return id;
    }

    private void wire() {
        bus.subscribe(TemperatureChanged.class, this::onTemperature);
        bus.subscribe(TargetChanged.class, this::onTarget);
        bus.subscribe(ModeChanged.class, this::onMode);
        bus.subscribe(Tick.class, this::onTick);
    }

    private void onTemperature(TemperatureChanged ev) {
        this.lastTemp = ev.celsius;
        decide();
    }

    private void onTarget(TargetChanged ev) {
        this.targetC = ev.targetC;
        decide();
    }

    private void onMode(ModeChanged ev) {
        this.mode = ev.mode;
        decide();
    }

    private void onTick(Tick ev) {
        schedules.targetFor(LocalTime.ofInstant(ev.at, ZoneId.systemDefault()))
                .ifPresent(t -> bus.publish(new TargetChanged(t, ev.at)));
    }

    private void decide() {
        if (mode == ModeChanged.Mode.OFF || lastTemp == null) {
            bus.publish(new HVACCommand(HVACCommand.Cmd.OFF, clock.now()));
            return;
        }
        double diff = lastTemp - targetC;
        switch (mode) {
            case HEAT:
                bus.publish(new HVACCommand(diff < -0.5 ? HVACCommand.Cmd.HEAT_ON : HVACCommand.Cmd.OFF, clock.now()));
                break;
            case COOL:
                bus.publish(new HVACCommand(diff > 0.5 ? HVACCommand.Cmd.COOL_ON : HVACCommand.Cmd.OFF, clock.now()));
                break;
            case AUTO:
                if (diff > 0.5)
                    bus.publish(new HVACCommand(HVACCommand.Cmd.COOL_ON, clock.now()));
                else if (diff < -0.5)
                    bus.publish(new HVACCommand(HVACCommand.Cmd.HEAT_ON, clock.now()));
                else
                    bus.publish(new HVACCommand(HVACCommand.Cmd.OFF, clock.now()));
                break;
            case FAN:
                bus.publish(new HVACCommand(HVACCommand.Cmd.FAN_ON, clock.now()));
                break;
            default:
                bus.publish(new HVACCommand(HVACCommand.Cmd.OFF, clock.now()));
        }
    }

    ModeChanged.Mode mode() {
        return mode;
    }

    double targetC() {
        return targetC;
    }

    Optional<Double> lastTemp() {
        return Optional.ofNullable(lastTemp);
    }
}

// ====== App wiring ======

final class AppContext {
    final EventBus bus;
    final Clock clock;
    final ThermometerSensor sensor;
    final HVACActuatorImpl hvac;
    final ScheduleService schedules;
    final ThermostatController controller;

    AppContext() {
        this.bus = new SimpleEventBus();
        this.clock = new SystemClock(ZoneId.systemDefault());
        this.sensor = new ThermometerSensor("temp.livingroom", 22.0, bus, clock);
        this.hvac = new HVACActuatorImpl("hvac.main");
        this.schedules = new ScheduleService();
        this.controller = new ThermostatController("ctrl.thermostat", bus, clock, schedules);

        // Actuator subscribes to commands
        bus.subscribe(HVACCommand.class, hvac::apply);

        // Seed initial events
        bus.publish(new TemperatureChanged(sensor.last(), clock.now()));
        bus.publish(new TargetChanged(controller.targetC(), clock.now()));
        bus.publish(new ModeChanged(controller.mode(), clock.now()));
    }
}

// ====== Console UI ======

final class ConsoleUI {
    private final AppContext ctx;

    ConsoleUI(AppContext ctx) {
        this.ctx = ctx;
    }

    void run() throws Exception {
        printHelp();
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while (true) {
            System.out.print("> ");
            line = br.readLine();
            if (line == null)
                break;
            String[] parts = line.trim().split("\\s+");
            if (parts.length == 0 || parts[0].isEmpty())
                continue;

            String cmd = parts[0].toLowerCase(Locale.ROOT);
            try {
                switch (cmd) {
                    case "exit":
                    case "quit":
                        return;
                    case "help":
                        printHelp();
                        break;
                    case "status":
                        printStatus();
                        break;
                    case "set-temp":
                        require(parts.length >= 2, "Usage: set-temp <Celsius>");
                        double t = Double.parseDouble(parts[1]);
                        ctx.bus.publish(new TargetChanged(t, ctx.clock.now()));
                        System.out.println("Target set to " + t + " °C");
                        break;
                    case "set-mode":
                        require(parts.length >= 2, "Usage: set-mode OFF|HEAT|COOL|AUTO|FAN");
                        ModeChanged.Mode m = ModeChanged.Mode.valueOf(parts[1].toUpperCase(Locale.ROOT));
                        ctx.bus.publish(new ModeChanged(m, ctx.clock.now()));
                        System.out.println("Mode set to " + m);
                        break;
                    case "sense":
                        require(parts.length >= 2, "Usage: sense <Celsius>");
                        double s = Double.parseDouble(parts[1]);
                        ctx.sensor.setSimulatedTemperature(s);
                        System.out.println("Sensed " + s + " °C");
                        break;
                    case "add-schedule":
                        require(parts.length >= 3, "Usage: add-schedule <HH:MM> <Celsius>");
                        LocalTime lt = LocalTime.parse(parts[1]);
                        double st = Double.parseDouble(parts[2]);
                        ctx.schedules.put(lt, st);
                        System.out.println("Schedule added " + lt + " -> " + st + " °C");
                        break;
                    case "list-schedule":
                        if (ctx.schedules.entries().isEmpty())
                            System.out.println("(no entries)");
                        else
                            ctx.schedules.entries()
                                    .forEach(e -> System.out.println(e.getKey() + " -> " + e.getValue() + " °C"));
                        break;
                    case "tick":
                        int mins = parts.length >= 2 ? Integer.parseInt(parts[1]) : 1;
                        // Why: advance time logically by publishing synthetic ticks; keeps design
                        // testable.
                        for (int i = 0; i < mins; i++)
                            ctx.bus.publish(new Tick(ctx.clock.now().plusSeconds(60L * i)));
                        System.out.println("Ticked " + mins + " minute(s).");
                        break;
                    default:
                        System.out.println("Unknown. Type 'help'.");
                }
            } catch (Exception ex) {
                System.out.println("Error: " + ex.getMessage());
            }
        }
    }

    private void printStatus() {
        ThermostatController c = ctx.controller;
        System.out.println("Mode: " + c.mode());
        System.out.println("Target: " + c.targetC() + " °C");
        System.out.println("Last Temp: " + c.lastTemp().map(x -> x + " °C").orElse("(none)"));
        System.out.println("HVAC: " + ctx.hvac.lastCommand());
    }

    private static void require(boolean cond, String msg) {
        if (!cond)
            throw new IllegalArgumentException(msg);
    }

    private static void printHelp() {
        System.out.println("Commands:");
        System.out.println("  status");
        System.out.println("  set-temp <Celsius>");
        System.out.println("  set-mode OFF|HEAT|COOL|AUTO|FAN");
        System.out.println("  sense <Celsius>         (inject sensor reading)");
        System.out.println("  add-schedule <HH:MM> <Celsius>");
        System.out.println("  list-schedule");
        System.out.println("  tick [minutes]");
        System.out.println("  help | exit");
    }
}

// ====== Main ======

public class App {
    public static void main(String[] args) throws Exception {
        AppContext ctx = new AppContext();
        new ConsoleUI(ctx).run();
    }
}
