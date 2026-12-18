using System.Windows;
using CamTether.Server.UI;
using CamTether.Server.Video;

namespace CamTether.Server;

static class Program
{
    [STAThread]
    static int Main(string[] args)
    {
        // копия программы с правами администратора — только добавить правила брандмауэра (Firewall.AddRule)
        if (args.Length == 1 && args[0] == Sys.Firewall.ElevatedArg) return Sys.Firewall.AddRuleElevated();

        using var mutex = new Mutex(true, @"Local\CamTether.Server.SingleInstance", out bool first);

        var app = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
        app.Resources.MergedDictionaries.Add(new ResourceDictionary
        {
            Source = new Uri("pack://application:,,,/CamTether;component/UI/Theme.xaml"),
        });
        app.DispatcherUnhandledException += (_, e) => { LogCrash(e.Exception); e.Handled = true; };
        AppDomain.CurrentDomain.UnhandledException += (_, e) => LogCrash(e.ExceptionObject as Exception);

        if (!first)
        {
            Dialog.Show(null, "CamTether уже запущен. Ищите иконку в области уведомлений.", DialogKind.Info);
            return 1;
        }

        try { NativeFiles.InstallResolver(); }
        catch (Exception ex)
        {
            LogCrash(ex);
            MessageBox.Show("CamTether не смог распаковать свои файлы.\n\n" + ex.Message, "CamTether", MessageBoxButton.OK, MessageBoxImage.Error);
            return 2;
        }

        // настройки читаем только в единственном экземпляре: второй мог бы затереть файл
        var settings = AppSettings.Load();
        bool hidden = args.Any(a => a.Equals("--minimized", StringComparison.OrdinalIgnoreCase));
        MainWindow window;
        try { window = new MainWindow(settings, hidden); }
        catch (Exception ex)
        {
            LogCrash(ex);
            MessageBox.Show("CamTether не смог запуститься.\n\n" + ex.Message + "\n\n" + Path.Combine(AppSettings.Dir, "error.log"), "CamTether",
                MessageBoxButton.OK, MessageBoxImage.Error);
            return 2;
        }
        if (hidden) window.Init();
        else window.Show();
        app.Run();
        return 0;
    }

    static void LogCrash(Exception? ex)
    {
        try
        {
            Directory.CreateDirectory(AppSettings.Dir);
            File.AppendAllText(Path.Combine(AppSettings.Dir, "error.log"), $"[{DateTime.Now:O}] {ex}\n\n");
        }
        catch { }
    }
}
